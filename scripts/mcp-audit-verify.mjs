#!/usr/bin/env node
/**
 * Checks a proof of the audit trail of MCP Studio away from the gateway, with node and openssl only.
 *
 *   node scripts/mcp-audit-verify.mjs proof.json [--keys keys.json] [--copies <dir>] [--tsa-ca ca.pem] [--openssl <path>]
 *
 * proof.json    the « Proof » of the audit page (GET .../workspaces/<id>/audit/_proof?from=&to=&rows=true)
 * --keys        the public keys to check the signatures with (the keys.json of the bucket), else the ones of the proof
 * --copies      the copies of the anchors, as the bucket holds them under its prefix (aws s3 sync s3://<bucket>/<prefix> <dir>)
 * --tsa-ca      the certificates the timestamps must chain to (the root of the timestamp authority), else the ones of the proof
 * --openssl     the openssl to check the timestamps with (openssl by default)
 *
 * It checks, for each trail (the calls, the payloads), that every seal is the one its hash says, signed by its key,
 * chained to the one before it, and, when the proof has the rows, that its rows give its Merkle root; then that every
 * anchor is the one its hash says, signed, chained, that it holds the seals of the proof, that its timestamp is over
 * its hash and signed by a trusted authority (openssl ts -verify), and that it is the copy of the bucket.
 *
 * Exit code: 0 when everything holds, 1 when something does not, 2 when the proof can not be read.
 */
import { createHash, createPublicKey, verify as verifySignature } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const args = process.argv.slice(2);
const option = (name) => {
  const i = args.indexOf(name);
  return i >= 0 ? args[i + 1] : undefined;
};
const file = args.find((a, i) => !a.startsWith('--') && !(i > 0 && args[i - 1].startsWith('--')));
if (!file) {
  console.error('usage: node scripts/mcp-audit-verify.mjs proof.json [--keys keys.json] [--copies <dir>] [--tsa-ca ca.pem] [--openssl <path>]');
  process.exit(2);
}

let proof;
try {
  proof = JSON.parse(readFileSync(file, 'utf8'));
  if (proof.type !== 'mcp-audit-proof') throw new Error('not a proof of the audit trail of MCP Studio');
} catch (e) {
  console.error(`${file} can not be read: ${e.message}`);
  process.exit(2);
}

const sha256 = (data) => createHash('sha256').update(data).digest();
const hex = (buf) => buf.toString('hex');
const tenant = proof.tenant;
const problems = [];
const notes = [];
const problem = (what) => problems.push(what);

/////////////////////////////////////////////////////////////////////////////////////////////////
// signatures
/////////////////////////////////////////////////////////////////////////////////////////////////

const jwks = option('--keys') ? JSON.parse(readFileSync(option('--keys'), 'utf8')) : proof.keys;
const keys = new Map((jwks.keys || []).map((k) => [k.kid, createPublicKey({ key: k, format: 'jwk' })]));

// the claims of a JWT signed with RS256 by one of the keys, or the reason it is not
function claimsOf(token) {
  const [h, p, s] = String(token || '').split('.');
  if (!s) return { error: 'its signature is not a JWT' };
  const header = JSON.parse(Buffer.from(h, 'base64url').toString('utf8'));
  if (header.alg !== 'RS256') return { error: `its signature is ${header.alg}, not RS256` };
  const key = keys.get(header.kid);
  if (!key) return { error: `its key ${header.kid} is not among the public keys` };
  if (!verifySignature('RSA-SHA256', Buffer.from(`${h}.${p}`), key, Buffer.from(s, 'base64url'))) return { error: 'its signature is not valid' };
  const claims = JSON.parse(Buffer.from(p, 'base64url').toString('utf8'));
  if (claims.iss !== 'otoroshi-mcp-studio') return { error: `its signature was issued by ${claims.iss}` };
  return { claims };
}

/////////////////////////////////////////////////////////////////////////////////////////////////
// seals
/////////////////////////////////////////////////////////////////////////////////////////////////

const leafOf = (row) => sha256(Buffer.concat([Buffer.from([0]), Buffer.from(`${row.id}\n${row.us}\n${row.raw}`, 'utf8')]));

// RFC 6962: the last node of an odd level goes up as it is
function merkleRoot(leaves) {
  if (leaves.length === 0) return hex(sha256(Buffer.alloc(0)));
  let level = leaves;
  while (level.length > 1) {
    const next = [];
    for (let i = 0; i < level.length; i += 2) next.push(i + 1 < level.length ? sha256(Buffer.concat([Buffer.from([1]), level[i], level[i + 1]])) : level[i]);
    level = next;
  }
  return hex(level[0]);
}

// the trail of the calls, the first one, is written without its name, as its first seals were
function sealCanonical(trail, s) {
  const scope = trail === 'calls' ? tenant : `${trail}|${tenant}`;
  return `mcp-audit-seal|v1|${scope}|${s.seq}|${s.from_us}|${s.from_id}|${s.to_us}|${s.to_id}|${s.count}|${s.merkle_root}|${s.prev_hash}`;
}

const sealsOf = new Map(); // trail -> Map(seq -> seal)
for (const t of proof.trails || []) {
  const seals = [...t.seals].sort((a, b) => a.seq - b.seq);
  sealsOf.set(t.trail, new Map(seals.map((s) => [s.seq, s])));
  let rows = 0;
  let checked = 0;
  for (const [i, s] of seals.entries()) {
    const where = `${t.trail} seal ${s.seq}`;
    if (hex(sha256(Buffer.from(sealCanonical(t.trail, s), 'utf8'))) !== s.hash) problem(`${where}: it was changed, its hash is not the one of what it holds`);
    const { claims, error } = claimsOf(s.signature);
    if (error) problem(`${where}: ${error}`);
    else if (claims.hash !== s.hash || claims.tenant !== tenant || claims.seq !== s.seq || (claims.trail || 'calls') !== t.trail) problem(`${where}: its signature is the one of another seal`);
    const before = seals[i - 1];
    if (s.seq === 1 && s.prev_hash !== '0'.repeat(64)) problem(`${where}: the first seal is chained to something`);
    if (before && before.seq === s.seq - 1 && s.prev_hash !== before.hash) problem(`${where}: the chain is broken, the seal before it is not the one it was made after`);
    if (before && before.seq !== s.seq - 1) problem(`${where}: the seals ${before.seq + 1} to ${s.seq - 1} are not in the proof`);
    if (Array.isArray(s.rows)) {
      // the first seal of the proof may start after rows it does not have: its rows are read from its first one
      if (s.rows.length !== s.count) problem(`${where}: ${s.count} ${t.trail} were sealed, the proof has ${s.rows.length}`);
      else if (merkleRoot(s.rows.map(leafOf)) !== s.merkle_root) problem(`${where}: its ${t.trail} were changed since they were sealed`);
      rows += s.rows.length;
    }
    checked += 1;
  }
  notes.push(`${t.trail}: ${checked} seal(s)${t.with_rows ? `, ${rows} ${t.trail} read again` : ' (the proof has no rows: their Merkle roots are not checked)'}`);
}

/////////////////////////////////////////////////////////////////////////////////////////////////
// timestamps
/////////////////////////////////////////////////////////////////////////////////////////////////

const openssl = option('--openssl') || 'openssl';
const work = mkdtempSync(join(tmpdir(), 'mcp-audit-'));
let ca = option('--tsa-ca');
if (!ca && proof.timestamp_authority && proof.timestamp_authority.trusted_certs && proof.timestamp_authority.trusted_certs.length > 0) {
  ca = join(work, 'ca.pem');
  writeFileSync(ca, proof.timestamp_authority.trusted_certs.join('\n'));
  notes.push('the timestamps are checked against the certificates the gateway trusts (the proof): give --tsa-ca to check them against your own');
}
let hasOpenssl = true;
try {
  execFileSync(openssl, ['version'], { stdio: 'pipe' });
} catch (e) {
  hasOpenssl = false;
  notes.push(`${openssl} is not there: the timestamps are not checked`);
}

function checkTimestamp(where, anchor) {
  const token = join(work, `${anchor.seq}.tst`);
  writeFileSync(token, Buffer.from(anchor.timestamp.token, 'base64'));
  let time = null;
  try {
    const text = execFileSync(openssl, ['ts', '-reply', '-token_in', '-in', token, '-text'], { stdio: 'pipe' }).toString();
    const m = /Time stamp:\s*(.+)/.exec(text);
    time = m ? m[1].trim() : null;
  } catch (e) {
    problem(`${where}: its timestamp is not a valid token`);
    return null;
  }
  if (!ca) {
    notes.push(`anchor ${anchor.seq}: no certificate to trust the timestamp authority with (--tsa-ca): its timestamp is not checked`);
    return time;
  }
  // the imprint (the hash of the anchor), the signature of the authority and its chain to the trusted certificates
  try {
    execFileSync(openssl, ['ts', '-verify', '-token_in', '-in', token, '-digest', anchor.hash, '-CAfile', ca], { stdio: 'pipe' });
  } catch (e) {
    problem(`${where}: openssl does not verify its timestamp: ${String(e.stderr || e.stdout || e.message).trim().split('\n').slice(-1)[0]}`);
  }
  return time;
}

/////////////////////////////////////////////////////////////////////////////////////////////////
// anchors
/////////////////////////////////////////////////////////////////////////////////////////////////

const anchorCanonical = (a) =>
  `mcp-audit-anchor|v1|${tenant}|${a.seq}|${a.anchored_us}|${[...a.heads]
    .sort((x, y) => (x.trail < y.trail ? -1 : 1))
    .map((h) => `${h.trail}:${h.seq}:${h.to_us}:${h.hash}`)
    .join(',')}|${a.prev_hash}`;

const copies = option('--copies');
const safe = (v) => String(v).replace(/[^A-Za-z0-9._-]/g, '_');
const anchors = [...(proof.anchors || [])].sort((a, b) => a.seq - b.seq);
const anchoredUntil = {}; // trail -> { seq, until, anchor, time }
for (const [i, a] of anchors.entries()) {
  const where = `anchor ${a.seq}`;
  const canonical = anchorCanonical(a);
  if (canonical !== a.canonical || hex(sha256(Buffer.from(canonical, 'utf8'))) !== a.hash) problem(`${where}: it was changed, its hash is not the one of what it holds`);
  const { claims, error } = claimsOf(a.signature);
  if (error) problem(`${where}: ${error}`);
  else if (claims.kind !== 'anchor' || claims.hash !== a.hash || claims.tenant !== tenant || claims.seq !== a.seq) problem(`${where}: its signature is the one of another anchor`);
  const before = anchors[i - 1];
  if (before && before.seq === a.seq - 1 && a.prev_hash !== before.hash) problem(`${where}: the chain is broken, the anchor before it is not the one it was made after`);
  if (before && before.seq !== a.seq - 1) problem(`${where}: the anchors ${before.seq + 1} to ${a.seq - 1} are not in the proof`);
  for (const h of a.heads) {
    const seal = sealsOf.get(h.trail) && sealsOf.get(h.trail).get(h.seq);
    if (seal && seal.hash !== h.hash) problem(`${where}: the seal ${h.seq} of the ${h.trail} it holds is not the one of the proof, the ${h.trail} were sealed again`);
  }
  let time = null;
  if (a.timestamp && hasOpenssl) time = checkTimestamp(where, a);
  else if (!a.timestamp) notes.push(`${where}: not stamped`);
  if (copies) {
    const path = join(copies, safe(tenant), 'anchors', `${String(a.seq).padStart(12, '0')}.json`);
    if (!existsSync(path)) problem(`${where}: its copy is not in ${copies}`);
    else {
      const copy = JSON.parse(readFileSync(path, 'utf8'));
      const same = copy.hash === a.hash && copy.signature === a.signature && copy.prev_hash === a.prev_hash && (copy.timestamp && copy.timestamp.token) === (a.timestamp && a.timestamp.token);
      if (!same) problem(`${where}: its copy is another anchor, it was changed after it was copied`);
    }
  }
  if (a.timestamp || copies) for (const h of a.heads) anchoredUntil[h.trail] = { seq: h.seq, until: new Date(Math.floor(h.to_us / 1000)).toISOString(), anchor: a.seq, time };
}
rmSync(work, { recursive: true, force: true });

/////////////////////////////////////////////////////////////////////////////////////////////////
// report
/////////////////////////////////////////////////////////////////////////////////////////////////

console.log(`Audit trail of ${tenant}, ${proof.from} to ${proof.to} (proof of ${proof.generated_at})`);
for (const n of notes) console.log(`  · ${n}`);
console.log(`  · ${anchors.length} anchor(s)${copies ? `, compared to the copies of ${copies}` : ''}`);
for (const [trail, a] of Object.entries(anchoredUntil)) {
  // a seal of the proof is held by an anchor when its chain goes up to the seal the anchor holds
  const seals = sealsOf.get(trail);
  const last = seals ? Math.max(...seals.keys()) : 0;
  console.log(`  · ${trail} sealed up to ${a.until} (seal ${a.seq}) are held by the anchor ${a.anchor}${a.time ? `, stamped ${a.time}` : ''}${last > a.seq ? `; the seals after ${a.seq} are not anchored yet` : ''}`);
}
if (problems.length === 0) {
  console.log('\nIntact: every seal, every row of the proof and every anchor holds.');
  process.exit(0);
} else {
  console.log(`\n${problems.length} problem(s):`);
  for (const p of problems) console.log(`  ✗ ${p}`);
  process.exit(1);
}
