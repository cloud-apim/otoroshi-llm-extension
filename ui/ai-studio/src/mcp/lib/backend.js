import { MCP_STUDIO_ADMIN_PATH, routeOf } from '../core/ops';
import { api, request } from '../../lib/api';
import { currentTenant, switchTenant } from '../../lib/bootstrap';

// The backend of MCP Studio in the Otoroshi backoffice: its admin api through the session of the signed-in user
// (what it does is checked against the rights of that user), and the backoffice routes of the studio for what
// streams (the chat).
const ADMIN_API = `/bo/api/proxy${MCP_STUDIO_ADMIN_PATH}`;
export const MCP_STUDIO_API = '/extensions/cloud-apim/extensions/ai-extension/mcp-studio';

export function mcpBackend() {
  return {
    run: (name, wsId, input) => {
      const route = routeOf(name, wsId, input);
      return request(route.method, `${ADMIN_API}${route.path}`, route.body);
    },
    info: () => api.get(`${ADMIN_API}/_info`),
    workspaces: {
      list: () => api.get(`${ADMIN_API}/workspaces`),
      // a workspace created in another organization is only seen from there: the studio goes there with it
      create: (form) =>
        api.post(`${ADMIN_API}/workspaces`, form).then((ws) => {
          if (form.organization && form.organization !== currentTenant()) switchTenant(form.organization);
          return ws;
        }),
      organizations: () => api.get(`${ADMIN_API}/organizations`),
    },
    // the preferences of the backoffice user (the theme, shared with AI Studio)
    prefs: { set: (key, value) => api.post(`/bo/api/me/preferences/${key}`, JSON.stringify(value)) },
    urls: {
      api: ADMIN_API,
      studio: MCP_STUDIO_API,
    },
  };
}
