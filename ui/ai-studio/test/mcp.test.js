// The operations registry of MCP Studio (src/mcp/core), run with `npm test` (node --test).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { ops, PERMISSIONS, routeOf } from '../src/mcp/core/ops.js';
import { DEFAULT_SYSTEM_PROMPT, systemPromptOf } from '../src/mcp/lib/systemprompt.js';
import { checkPeriod } from '../src/mcp/lib/audit.js';

// the routes of the MCP Studio admin api, read from the sources of its parts (studio/mcpstudio*.scala)
const DIR = new URL('../../../src/main/scala/com/cloud/apim/otoroshi/extensions/aigateway/studio/', import.meta.url);
const SOURCES = readdirSync(DIR)
  .filter((f) => f.startsWith('mcpstudio') && f.endsWith('.scala'))
  .map((f) => readFileSync(new URL(f, DIR), 'utf8'))
  .join('\n');
const ROUTES = [...SOURCES.matchAll(/route\("(GET|POST|PUT|PATCH|DELETE)", "([^"]+)"/g)].map(([, method, path]) => `${method} ${path}`);

test('every operation declares a known access', () => {
  Object.entries(ops).forEach(([name, op]) => assert.ok(PERMISSIONS.includes(op.access), name));
});

test('every operation is served by a route of the mcp studio admin api', () => {
  assert.ok(ROUTES.length > 10, 'the routes of the mcp studio api are read');
  Object.entries(ops).forEach(([name, op]) => {
    const path = `/workspaces/:id${op.path}`;
    assert.ok(ROUTES.includes(`${op.method} ${path}`), `${name}: ${op.method} ${path}`);
  });
});

test('the route of an operation takes its params, its query and its body from the input', () => {
  const route = routeOf('servers.update', 'ws 1', { sid: 'srv/1', query: { force: true, none: null }, body: { name: 'x' } });
  assert.deepEqual(route, { method: 'PUT', path: '/workspaces/ws%201/servers/srv%2F1?force=true', body: { name: 'x' } });
  assert.throws(() => routeOf('servers.update', 'ws', {}), /needs 'sid'/);
  assert.throws(() => routeOf('nope', 'ws'), /unknown operation/);
  assert.throws(() => routeOf('keys.delete', 'ws', { kid: '..' }), /invalid 'kid'/);
});

test('the system prompt of the chat has the model call the tools with an app first, and says nothing of apps without one', () => {
  const server = { name: 'Travel', description: 'Trips' };
  const date = new Date('2026-12-02T10:00:00Z');
  const withApps = systemPromptOf(null, { server, user: 'Anna', apps: ['get_forecast', 'show_map'], date });
  assert.match(withApps, /^- These tools show their result in an app, an interface the user sees right in the conversation: get_forecast, show_map\. When one of them can answer, call it first/m);
  assert.ok(withApps.includes('do not repeat it, only add what it does not show'));
  assert.ok(withApps.indexOf('show their result in an app') < withApps.indexOf('Never make up'));
  const without = systemPromptOf(null, { server, user: 'Anna', apps: [], date });
  assert.ok(!without.includes('{apps}') && !without.includes('in an app'), without);
  // the rules stay one list, without a blank line where the variable was
  assert.match(without, /several calls in a row are fine\.\n- Never make up/i);
  // a prompt of its own, without the variable, is left as it is
  assert.equal(systemPromptOf('Be brief.', { server, apps: ['get_forecast'], date }), 'Be brief.');
  assert.ok(DEFAULT_SYSTEM_PROMPT.includes('{apps}'));
});

test('the check of a period goes on until its end, and its parts add up to one report', async () => {
  const part = (calls, anchors, complete, altered = 0) => ({
    complete,
    intact: complete && altered === 0,
    next: { calls, payloads: 0, anchors },
    trails: [{ trail: 'calls', complete, checked: 200, rows: 1000, altered, waiting_signature: 1, seals: altered ? [{ seq: calls, ok: false }] : [], intact: complete && altered === 0 }],
    anchors: { complete: true, checked: 1, altered: 0, anchors: [{ seq: anchors }], issues: [], intact: true },
  });
  const run = async (parts) => {
    const asked = [];
    const seen = [];
    const report = await checkPeriod(
      async (after) => {
        asked.push(after);
        return parts[asked.length - 1];
      },
      (r) => {
        seen.push(r.intact);
      }
    );
    return { asked, seen, report };
  };
  const whole = await run([part(200, 1, false), part(400, 2, false), part(600, 3, true)]);
  assert.deepEqual(whole.asked, [undefined, { calls: 200, payloads: 0, anchors: 1 }, { calls: 400, payloads: 0, anchors: 2 }]);
  // never intact before its end
  assert.deepEqual(whole.seen, [false, false, true]);
  assert.equal(whole.report.trails[0].checked, 600);
  assert.equal(whole.report.trails[0].rows, 3000);
  assert.equal(whole.report.trails[0].waiting_signature, 3);
  assert.equal(whole.report.anchors.anchors.length, 3);
  // a seal altered in a part is altered in the whole period
  const altered = await run([part(200, 1, false, 1), part(400, 2, true)]);
  assert.equal(altered.report.intact, false);
  assert.equal(altered.report.complete, true);
  assert.equal(altered.report.trails[0].altered, 1);
  assert.deepEqual(altered.report.trails[0].seals.map((x) => x.seq), [200]);
  // a part that does not go further ends the check, not complete
  const stuck = await run([part(200, 1, false), part(200, 1, false)]);
  assert.equal(stuck.report.complete, false);
  assert.equal(stuck.report.intact, false);
});
