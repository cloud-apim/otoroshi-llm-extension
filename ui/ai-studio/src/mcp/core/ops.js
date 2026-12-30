// The operations of an MCP Studio workspace, the way core/ops.js declares the ones of AI Studio: each names the
// access it needs and the route of the MCP Studio admin api (studio/mcpstudioapi.scala) that serves it. That api
// builds and reads the entities of the workspace with the rights of its caller. Nothing here depends on the
// browser.

// where the MCP Studio admin api is served
export const MCP_STUDIO_ADMIN_PATH = '/api/extensions/cloud-apim/extensions/ai-extension/mcp-studio';

// the permissions on a workspace
export const PERMISSIONS = [
  'workspace:read',
  'config:read',
  'config:write',
  'keys:manage',
  'activity:read',
  'audit:read',
  // the calls of the whole organization, which the audit trail seals
  'audit:rows',
  'chat:use',
  'workspace:delete',
];

const METHODS = ['GET', 'POST', 'PUT', 'PATCH', 'DELETE'];

// An operation without a known access or a route fails the loading of the whole registry
function defineOps(ops) {
  Object.entries(ops).forEach(([name, op]) => {
    if (!PERMISSIONS.includes(op.access)) throw new Error(`the operation '${name}' declares no known access`);
    if (!METHODS.includes(op.method) || typeof op.path !== 'string') throw new Error(`the operation '${name}' has no route`);
  });
  return Object.freeze(ops);
}

// `path` is relative to the workspace (`/workspaces/:ws`), its `:params` come from the input of the call.
// `audit` marks the writes, `reveals` gives a secret, `secretOnce` gives the secret of what it creates or resets.
export const ops = defineOps({
  // workspace
  'workspace.get': { access: 'workspace:read', method: 'GET', path: '' },
  'workspace.update': { access: 'config:write', method: 'PATCH', path: '', audit: true },
  'workspace.delete': { access: 'workspace:delete', method: 'DELETE', path: '', audit: true },

  // servers: a virtual server and its route each
  'servers.list': { access: 'config:read', method: 'GET', path: '/servers' },
  'servers.get': { access: 'config:read', method: 'GET', path: '/servers/:sid' },
  'servers.create': { access: 'config:write', method: 'POST', path: '/servers', audit: true },
  'servers.update': { access: 'config:write', method: 'PUT', path: '/servers/:sid', audit: true },
  'servers.delete': { access: 'config:write', method: 'DELETE', path: '/servers/:sid', audit: true },
  // what a client of the server sees (tools, resources, prompts, names served twice)
  'servers.preview': { access: 'config:read', method: 'POST', path: '/servers/:sid/_preview' },
  // a call of the playground, for real: only who writes the workspace
  'servers.rpc': { access: 'chat:use', method: 'POST', path: '/servers/:sid/_rpc', audit: true },
  // what OpenAI checks when the server is submitted to the ChatGPT app directory, and what its form asks for
  'servers.readiness': { access: 'config:read', method: 'GET', path: '/servers/:sid/_readiness' },
  // a server published in the app directory of ChatGPT: its submission sheet, its versions and their switch
  'publications.list': { access: 'config:read', method: 'GET', path: '/publications' },
  'publication.get': { access: 'config:read', method: 'GET', path: '/servers/:sid/publication' },
  'publication.save': { access: 'config:write', method: 'PUT', path: '/servers/:sid/publication', audit: true },
  'publication.export': { access: 'config:read', method: 'GET', path: '/servers/:sid/publication/_export' },
  'publication.candidate': { access: 'config:write', method: 'POST', path: '/servers/:sid/publication/_candidate', audit: true },
  'publication.discard': { access: 'config:write', method: 'DELETE', path: '/servers/:sid/publication/_candidate', audit: true },
  'publication.diff': { access: 'config:read', method: 'GET', path: '/servers/:sid/publication/_diff' },
  'publication.switch': { access: 'config:write', method: 'POST', path: '/servers/:sid/publication/_switch', audit: true },
  'publication.unschedule': { access: 'config:write', method: 'DELETE', path: '/servers/:sid/publication/_schedule', audit: true },
  'publication.rollback': { access: 'config:write', method: 'POST', path: '/servers/:sid/publication/_rollback', audit: true },
  'publication.retire': { access: 'config:write', method: 'POST', path: '/servers/:sid/publication/_retire', audit: true },

  // sources: the MCP servers and the OpenAPI specs the servers are built on
  'sources.list': { access: 'config:read', method: 'GET', path: '/sources' },
  'sources.get': { access: 'config:read', method: 'GET', path: '/sources/:rid' },
  'sources.create': { access: 'config:write', method: 'POST', path: '/sources', audit: true },
  'sources.update': { access: 'config:write', method: 'PUT', path: '/sources/:rid', audit: true },
  'sources.delete': { access: 'config:write', method: 'DELETE', path: '/sources/:rid', audit: true },
  'sources.probe': { access: 'config:write', method: 'POST', path: '/sources/_probe' },

  // functions: the tools a workspace defines itself (http, JavaScript, workflow, route of the gateway)
  // the prompts of the workspace (a text or messages), offered by its servers under names of their own
  'prompts.list': { access: 'config:read', method: 'GET', path: '/prompts' },
  'prompts.get': { access: 'config:read', method: 'GET', path: '/prompts/:pid' },
  'prompts.create': { access: 'config:write', method: 'POST', path: '/prompts', audit: true },
  'prompts.update': { access: 'config:write', method: 'PUT', path: '/prompts/:pid', audit: true },
  'prompts.delete': { access: 'config:write', method: 'DELETE', path: '/prompts/:pid', audit: true },
  // a prompt as a client gets it with some arguments, saved or still a draft
  'prompts.render': { access: 'config:read', method: 'POST', path: '/prompts/_render' },
  'functions.list': { access: 'config:read', method: 'GET', path: '/functions' },
  'functions.get': { access: 'config:read', method: 'GET', path: '/functions/:fid' },
  'functions.create': { access: 'config:write', method: 'POST', path: '/functions', audit: true },
  'functions.update': { access: 'config:write', method: 'PUT', path: '/functions/:fid', audit: true },
  'functions.delete': { access: 'config:write', method: 'DELETE', path: '/functions/:fid', audit: true },
  // a call of a function, saved or still a draft, for real
  'functions.test': { access: 'config:write', method: 'POST', path: '/functions/_test', audit: true },
  // the routes of the gateway a function can call
  'functions.routes': { access: 'config:read', method: 'GET', path: '/functions/_routes' },
  // the workflows of the gateway a function can run
  'functions.workflows': { access: 'config:read', method: 'GET', path: '/functions/_workflows' },

  // apps: the interfaces the tools show their results in (MCP Apps), bound to tools of the servers
  'apps.list': { access: 'config:read', method: 'GET', path: '/apps' },
  'apps.get': { access: 'config:read', method: 'GET', path: '/apps/:aid' },
  'apps.create': { access: 'config:write', method: 'POST', path: '/apps', audit: true },
  'apps.update': { access: 'config:write', method: 'PUT', path: '/apps/:aid', audit: true },
  'apps.delete': { access: 'config:write', method: 'DELETE', path: '/apps/:aid', audit: true },
  // the app as a host gets it (one html document), saved or a draft of the editor
  'apps.render': { access: 'config:read', method: 'POST', path: '/apps/_render' },

  // identity providers: the OAuth2 / OIDC servers the servers protected by OAuth2 trust
  'identity.list': { access: 'config:read', method: 'GET', path: '/identity-providers' },
  'identity.get': { access: 'config:read', method: 'GET', path: '/identity-providers/:pid' },
  'identity.create': { access: 'config:write', method: 'POST', path: '/identity-providers', audit: true },
  'identity.update': { access: 'config:write', method: 'PUT', path: '/identity-providers/:pid', audit: true },
  'identity.delete': { access: 'config:write', method: 'DELETE', path: '/identity-providers/:pid', audit: true },
  'identity.discover': { access: 'config:write', method: 'POST', path: '/identity-providers/_discover' },

  // the test chat: a completion of a model given the tools of a server, streamed, on behalf of the user the
  // AI-Studio-User-Email header names (the backoffice studio uses its own route, for the signed-in user)
  'chat.completions': { access: 'chat:use', method: 'POST', path: '/chat/completions' },
  // the test profiles of the workspace: a model, its settings, a prompt, who the tools are called as
  'chat.profiles.list': { access: 'chat:use', method: 'GET', path: '/chat/profiles' },
  'chat.profiles.create': { access: 'config:write', method: 'POST', path: '/chat/profiles', audit: true },
  'chat.profiles.update': { access: 'config:write', method: 'PUT', path: '/chat/profiles/:pid', audit: true },
  'chat.profiles.delete': { access: 'config:write', method: 'DELETE', path: '/chat/profiles/:pid', audit: true },
  // the models the chat can pick on a provider (the backoffice studio uses its own route too)
  'chat.models': { access: 'chat:use', method: 'GET', path: '/chat/models/:pid' },

  // the activity of the servers, always narrowed to the workspace (or one of its servers) by the api
  'analytics.query': { access: 'activity:read', method: 'POST', path: '/analytics/_query' },
  // the seals of the audit trail of the organization of the workspace (danger zone: seal the audit trail)
  'audit.seals': { access: 'activity:read', method: 'GET', path: '/audit/_seals' },
  'audit.verify': { access: 'activity:read', method: 'POST', path: '/audit/_verify' },
  'audit.keys': { access: 'activity:read', method: 'GET', path: '/audit/_seal-keys' },
  // the seals and anchors of a period, for an auditor to check them away from the gateway (scripts/mcp-audit-verify.mjs)
  'audit.proof': { access: 'activity:read', method: 'GET', path: '/audit/_proof' },

  // alerts, the channels they are posted to, and the probes of the sources
  'alerts.list': { access: 'activity:read', method: 'GET', path: '/alerts' },
  'alerts.kinds': { access: 'activity:read', method: 'GET', path: '/alerts/_kinds' },
  'alerts.history': { access: 'activity:read', method: 'GET', path: '/alerts/_history' },
  'alerts.create': { access: 'config:write', method: 'POST', path: '/alerts', audit: true },
  'alerts.update': { access: 'config:write', method: 'PUT', path: '/alerts/:aid', audit: true },
  'alerts.delete': { access: 'config:write', method: 'DELETE', path: '/alerts/:aid', audit: true },
  'channels.list': { access: 'activity:read', method: 'GET', path: '/alert-channels' },
  'channels.save': { access: 'config:write', method: 'PUT', path: '/alert-channels', audit: true },
  'channels.test': { access: 'config:write', method: 'POST', path: '/alert-channels/:cid/_test' },
  'probes.run': { access: 'config:write', method: 'POST', path: '/probes/_run' },

  // api keys
  'keys.list': { access: 'config:read', method: 'GET', path: '/apikeys' },
  'keys.get': { access: 'config:read', method: 'GET', path: '/apikeys/:kid' },
  // the read of a key giving its secret, for who manages the keys (AI Studio Enterprise records who revealed it)
  'keys.reveal': { access: 'keys:manage', method: 'GET', path: '/apikeys/:kid', audit: true, reveals: true },
  'keys.create': { access: 'keys:manage', method: 'POST', path: '/apikeys', audit: true, secretOnce: true },
  'keys.update': { access: 'keys:manage', method: 'PUT', path: '/apikeys/:kid', audit: true },
  'keys.resetSecret': { access: 'keys:manage', method: 'POST', path: '/apikeys/:kid/_reset-secret', audit: true, secretOnce: true },
  'keys.delete': { access: 'keys:manage', method: 'DELETE', path: '/apikeys/:kid', audit: true },
});

// one segment of a path, never `.` or `..` (a url resolves them)
function segment(name, param, value) {
  const text = String(value);
  if (text === '.' || text === '..') throw new Error(`the operation '${name}' got an invalid '${param}'`);
  return encodeURIComponent(text);
}

/**
 * The http call of an operation: `input` gives the `:params` of its path by name, `query` (values left out when
 * null, undefined or false) and `body`.
 */
export function routeOf(name, wsId, input = {}) {
  const op = Object.hasOwn(ops, name) ? ops[name] : null;
  if (!op) throw new Error(`unknown operation '${name}'`);
  const path = op.path.replace(/:([a-z]+)/g, (_, param) => {
    const value = input[param];
    if (value === undefined || value === null || value === '') throw new Error(`the operation '${name}' needs '${param}'`);
    return segment(name, param, value);
  });
  const query = Object.entries(input.query || {})
    .filter(([, value]) => value !== undefined && value !== null && value !== false)
    .map(([key, value]) => `${encodeURIComponent(key)}=${encodeURIComponent(String(value))}`)
    .join('&');
  return { method: op.method, path: `/workspaces/${segment(name, 'workspace', wsId)}${path}${query ? `?${query}` : ''}`, body: input.body };
}
