// The operations registry of MCP Studio (src/mcp/core), run with `npm test` (node --test).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { ops, PERMISSIONS, routeOf } from '../src/mcp/core/ops.js';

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
