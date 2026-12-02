// The operations registry of MCP Studio (src/mcp/core), run with `npm test` (node --test).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { ops, PERMISSIONS, routeOf } from '../src/mcp/core/ops.js';
import { DEFAULT_SYSTEM_PROMPT, systemPromptOf } from '../src/mcp/lib/systemprompt.js';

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
