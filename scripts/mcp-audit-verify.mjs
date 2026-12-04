#!/usr/bin/env node
/**
 * Checks a proof of the audit trail of MCP Studio away from the gateway, with node (24 or later) and openssl only.
 *
 *   node scripts/mcp-audit-verify.mjs proof.json [--keys keys.json] [--copies <dir>] [--tsa-ca ca.pem] [--openssl <path>]
 *
 * proof.json    the « Proof » of the audit page (GET .../workspaces/<id>/audit/_proof?from=&to=&rows=true)
 * --keys        the public keys to check the signatures with (the keys.json of the bucket), else the ones of the proof
 * --copies      the copies of the anchors, as the bucket holds them under its prefix (aws s3 sync s3://<bucket>/<prefix> <dir>)
 * --tsa-ca      the certificates the timestamps of the third party authorities must chain to (their roots), else the
 *               ones of the proof
 * --openssl     the openssl to check the timestamps with (openssl by default, 3.5 or later for the post-quantum ones)
 *
 * It checks, for each trail (the calls, the payloads), that every seal is the one its hash says (SHA-512), chained to
 * the one before it, held by a signature (its own, or the next one through the chain: RSA or ECDSA with SHA-512, or
 * ML-DSA-87 and SLH-DSA-SHA2-256s together), and, when the proof has the rows, that its rows give its Merkle root; then
 * that every anchor is the one its hash says, signed, chained, that it holds the seals of the proof, that each of its
 * timestamps is over its hash and signed by a trusted authority (openssl cms -verify: openssl ts does not know the
 * post-quantum algorithms), and that it is the copy of the bucket.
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
  if (proof.v !== 2) throw new Error(`a proof of version ${proof.v}, this script reads the version 2`);
} catch (e) {
  console.error(`${file} can not be read: ${e.message}`);
  process.exit(2);
}

const sha512 = (data) => createHash('sha512').update(data).digest();
const hex = (buf) => buf.toString('hex');
const ZERO = '0'.repeat(128);
const tenant = proof.tenant;
const problems = [];
const notes = [];
const problem = (what) => problems.push(what);

/////////////////////////////////////////////////////////////////////////////////////////////////
// signatures
/////////////////////////////////////////////////////////////////////////////////////////////////

const keysDoc = option('--keys') ? JSON.parse(readFileSync(option('--keys'), 'utf8')) : { keys: proof.keys, internal_timestamp_authority: proof.internal_timestamp_authority };
const keys = new Map((keysDoc.keys || []).map((k) => [k.kid, { alg: k.alg, key: createPublicKey(k.pem) }]));
const HYBRID = ['ML-DSA-87', 'SLH-DSA-SHA2-256s'];
const SETS = [['RSA-SHA512'], ['ECDSA-SHA512'], HYBRID];

// what is wrong with the signatures of a seal or an anchor (`kind`) of a hash, nothing when they hold
function signatureIssues(kind, hash, signatures) {
  if (!Array.isArray(signatures) || signatures.length === 0) return ['it carries no signature'];
  const message = Buffer.from(`mcp-audit-${kind}|${hash}`, 'utf8');
  const issues = [];
  for (const s of signatures) {
    const k = keys.get(s.kid);
    if (!k) issues.push(`its key ${s.kid} is not among the public keys: its ${s.alg} signature can not be checked`);
    else if (k.alg !== s.alg) issues.push(`its ${s.alg} signature names the key ${s.kid}, a ${k.alg} key`);
    else {
      const digest = s.alg === 'RSA-SHA512' || s.alg === 'ECDSA-SHA512' ? 'sha512' : null;
      let ok = false;
      try {
        ok = verifySignature(digest, message, k.key, Buffer.from(s.sig, 'base64'));
      } catch (e) {
        ok = false;
      }
      if (!ok) issues.push(`its ${s.alg} signature is not valid`);
    }
  }
  // whole sets only (a seal signed in the classic mode, then switched to post-quantum, carries both)
  const algs = new Set(signatures.map((s) => s.alg));
  const partial = SETS.filter((set) => set.some((a) => algs.has(a)) && !set.every((a) => algs.has(a))).flatMap((set) => set.filter((a) => algs.has(a)));
  const unknown = [...algs].filter((a) => !SETS.some((set) => set.includes(a)));
  if (partial.length || unknown.length) issues.push(`its signatures are not a whole set: ${[...new Set([...partial, ...unknown])].sort().join(' + ')}`);
  return issues;
}

/////////////////////////////////////////////////////////////////////////////////////////////////
// seals
/////////////////////////////////////////////////////////////////////////////////////////////////

const leafOf = (row) => sha512(Buffer.concat([Buffer.from([0]), Buffer.from(`${row.id}\n${row.us}\n${row.raw}`, 'utf8')]));

// RFC 6962 with SHA-512: the last node of an odd level goes up as it is
function merkleRoot(leaves) {
  if (leaves.length === 0) return hex(sha512(Buffer.alloc(0)));
  let level = leaves;
  while (level.length > 1) {
    const next = [];
    for (let i = 0; i < level.length; i += 2) next.push(i + 1 < level.length ? sha512(Buffer.concat([Buffer.from([1]), level[i], level[i + 1]])) : level[i]);
    level = next;
  }
  return hex(level[0]);
}

const sealCanonical = (trail, s) =>
  `mcp-audit-seal|v2|${trail}|${tenant}|${s.seq}|${s.from_us}|${s.from_id}|${s.to_us}|${s.to_id}|${s.count}|${s.merkle_root}|${s.prev_hash}`;

const sealsOf = new Map(); // trail -> Map(seq -> seal)
const algorithms = new Set();
for (const t of proof.trails || []) {
  const seals = [...t.seals].sort((a, b) => a.seq - b.seq);
  sealsOf.set(t.trail, new Map(seals.map((s) => [s.seq, s])));
  let rows = 0;
  const unchanged = new Map(); // seq -> its hash is the one of what it holds
  const signedOk = new Map(); // seq -> signed, and its signatures hold
  for (const [i, s] of seals.entries()) {
    const where = `${t.trail} seal ${s.seq}`;
    const same = hex(sha512(Buffer.from(sealCanonical(t.trail, s), 'utf8'))) === s.hash;
    unchanged.set(s.seq, same);
    if (!same) problem(`${where}: it was changed, its hash is not the one of what it holds`);
    if (s.signatures) {
      const issues = signatureIssues('seal', s.hash, s.signatures);
      issues.forEach((issue) => problem(`${where}: ${issue}`));
      signedOk.set(s.seq, issues.length === 0);
      s.signatures.forEach((sig) => algorithms.add(sig.alg));
    }
    const before = seals[i - 1];
    if (s.seq === 1 && s.prev_hash !== ZERO) problem(`${where}: the first seal is chained to something`);
    if (before && before.seq === s.seq - 1 && s.prev_hash !== before.hash) problem(`${where}: the chain is broken, the seal before it is not the one it was made after`);
    if (before && before.seq !== s.seq - 1) problem(`${where}: the seals ${before.seq + 1} to ${s.seq - 1} are not in the proof`);
    if (Array.isArray(s.rows)) {
      // the first seal of the proof may start after rows it does not have: its rows are read from its first one
      if (s.rows.length !== s.count) problem(`${where}: ${s.count} ${t.trail} were sealed, the proof has ${s.rows.length}`);
      else if (merkleRoot(s.rows.map(leafOf)) !== s.merkle_root) problem(`${where}: its ${t.trail} were changed since they were sealed`);
      rows += s.rows.length;
    }
  }
  // a seal is held by a signature when it is unchanged and signed, or chained to the next one, held
  const held = new Map();
  for (let i = seals.length - 1; i >= 0; i--) {
    const s = seals[i];
    const next = seals[i + 1];
    const linked = !!next && next.seq === s.seq + 1 && next.prev_hash === s.hash && held.get(next.seq);
    held.set(s.seq, unchanged.get(s.seq) && (signedOk.get(s.seq) === true || linked));
  }
  const notHeld = seals.filter((s) => !held.get(s.seq)).map((s) => s.seq);
  const lastSigned = Math.max(0, ...seals.filter((s) => signedOk.get(s.seq)).map((s) => s.seq));
  for (const seq of notHeld) if (seq < lastSigned && unchanged.get(seq)) problem(`${t.trail} seal ${seq}: no signature holds it, the chain up to the next signature is broken`);
  const tail = notHeld.filter((seq) => seq > lastSigned);
  notes.push(`${t.trail}: ${seals.length} seal(s)${t.with_rows ? `, ${rows} ${t.trail} read again` : ' (the proof has no rows: their Merkle roots are not checked)'}${tail.length ? `; the seals ${tail[0]} to ${tail[tail.length - 1]} are not signed yet` : ''}`);
}
if (algorithms.size) notes.push(`signed with ${[...algorithms].sort().join(', ')}`);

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
let internalCa = null;
if (keysDoc.internal_timestamp_authority && keysDoc.internal_timestamp_authority.length > 0) {
  internalCa = join(work, 'internal.pem');
  writeFileSync(internalCa, keysDoc.internal_timestamp_authority.join('\n'));
}
let hasOpenssl = true;
try {
  execFileSync(openssl, ['version'], { stdio: 'pipe' });
} catch (e) {
  hasOpenssl = false;
  notes.push(`${openssl} is not there: the timestamps are not checked`);
}
let stampedByGateway = false;

function checkTimestamp(where, anchor, stamp, i) {
  const internal = String(stamp.authority || '').startsWith('internal:');
  const name = `${where} (${stamp.authority})`;
  const token = join(work, `${anchor.seq}-${i}.tst`);
  writeFileSync(token, Buffer.from(stamp.token, 'base64'));
  let text;
  try {
    text = execFileSync(openssl, ['ts', '-reply', '-token_in', '-in', token, '-text'], { stdio: 'pipe' }).toString();
  } catch (e) {
    problem(`${name}: its timestamp is not a valid token`);
    return null;
  }
  const time = (/Time stamp:\s*(.+)/.exec(text) || [])[1];
  // the imprint: the hash of the anchor, in SHA-512
  const algorithm = ((/Hash Algorithm:\s*(\S+)/.exec(text) || [])[1] || '').toLowerCase();
  const data = (text.split('Message data:')[1] || '').split(/\n(?=\S)/)[0];
  const imprint = [...data.matchAll(/^\s*[0-9a-f]{4} - ((?:[0-9a-f]{2}[ -]){0,15}[0-9a-f]{2})/gm)].map((m) => m[1].replace(/[ -]/g, '')).join('');
  if (algorithm !== 'sha512') problem(`${name}: its timestamp is not over a SHA-512 hash`);
  else if (imprint !== anchor.hash) problem(`${name}: its timestamp is the one of something else, it is not over the hash of the anchor`);
  const trust = internal ? internalCa : ca;
  if (internal) stampedByGateway = true;
  if (!trust) {
    notes.push(`${name}: no certificate to trust its authority with${internal ? '' : ' (--tsa-ca)'}: who signed its timestamp is not checked`);
    return time;
  }
  // the signature of the authority and its chain to the trusted certificates, for timestamping
  try {
    execFileSync(openssl, ['cms', '-verify', '-inform', 'DER', '-in', token, '-binary', '-CAfile', trust, '-purpose', 'timestampsign', '-out', join(work, 'tst.der')], { stdio: 'pipe' });
  } catch (e) {
    problem(`${name}: openssl does not verify its timestamp: ${String(e.stderr || e.stdout || e.message).trim().split('\n').slice(-1)[0]}`);
  }
  return time;
}

/////////////////////////////////////////////////////////////////////////////////////////////////
// anchors
/////////////////////////////////////////////////////////////////////////////////////////////////

const anchorCanonical = (a) =>
  `mcp-audit-anchor|v2|${tenant}|${a.seq}|${a.anchored_us}|${[...a.heads]
    .sort((x, y) => (x.trail < y.trail ? -1 : 1))
    .map((h) => `${h.trail}:${h.seq}:${h.to_us}:${h.hash}`)
    .join(',')}|${a.prev_hash}`;

const tokensOf = (doc) => (doc.timestamps || []).map((t) => t.token);
const copies = option('--copies');
const safe = (v) => String(v).replace(/[^A-Za-z0-9._-]/g, '_');
const anchors = [...(proof.anchors || [])].sort((a, b) => a.seq - b.seq);
const anchoredUntil = {}; // trail -> { seq, until, anchor, time }
for (const [i, a] of anchors.entries()) {
  const where = `anchor ${a.seq}`;
  const canonical = anchorCanonical(a);
  if (canonical !== a.canonical || hex(sha512(Buffer.from(canonical, 'utf8'))) !== a.hash) problem(`${where}: it was changed, its hash is not the one of what it holds`);
  signatureIssues('anchor', a.hash, a.signatures).forEach((issue) => problem(`${where}: ${issue}`));
  const before = anchors[i - 1];
  if (a.seq === 1 && a.prev_hash !== ZERO) problem(`${where}: the first anchor is chained to something`);
  if (before && before.seq === a.seq - 1 && a.prev_hash !== before.hash) problem(`${where}: the chain is broken, the anchor before it is not the one it was made after`);
  if (before && before.seq !== a.seq - 1) problem(`${where}: the anchors ${before.seq + 1} to ${a.seq - 1} are not in the proof`);
  for (const h of a.heads) {
    const seal = sealsOf.get(h.trail) && sealsOf.get(h.trail).get(h.seq);
    if (seal && seal.hash !== h.hash) problem(`${where}: the seal ${h.seq} of the ${h.trail} it holds is not the one of the proof, the ${h.trail} were sealed again`);
  }
  let time = null;
  const stamps = a.timestamps || [];
  if (hasOpenssl) stamps.forEach((st, j) => {
    const t = checkTimestamp(where, a, st, j);
    if (t && !time) time = t;
  });
  if (stamps.length === 0) notes.push(`${where}: not stamped`);
  if (copies) {
    const path = join(copies, safe(tenant), 'anchors', `${String(a.seq).padStart(12, '0')}.json`);
    if (!existsSync(path)) problem(`${where}: its copy is not in ${copies}`);
    else {
      const copy = JSON.parse(readFileSync(path, 'utf8'));
      const same = copy.hash === a.hash && JSON.stringify(copy.signatures) === JSON.stringify(a.signatures) && copy.prev_hash === a.prev_hash && JSON.stringify(tokensOf(copy)) === JSON.stringify(tokensOf(a));
      if (!same) problem(`${where}: its copy is another anchor, it was changed after it was copied`);
    }
  }
  if (stamps.length > 0 || copies) for (const h of a.heads) anchoredUntil[h.trail] = { seq: h.seq, until: new Date(Math.floor(h.to_us / 1000)).toISOString(), anchor: a.seq, time };
}
if (stampedByGateway) notes.push('some anchors are stamped by the timestamp authority of the gateway itself: not a third party, only the copies of the bucket are out of its reach');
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
