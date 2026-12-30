import { routeOf, STUDIO_ADMIN_PATH } from '../core/ops';
import { api, request, STUDIO_API } from './api';
import { currentTenant, switchTenant } from './bootstrap';
import { threatStudioFor } from './threatstudio';

// What the pages call: the operations of a workspace (core/ops.js), the workspaces themselves, the provider
// catalog, and the urls the chat streams from. The edition decides how (main.jsx): the OSS studio installs the
// local backend below, AI Studio Enterprise one that asks its own server.
export const backend = {};

export function installBackend(impl) {
  Object.assign(backend, impl);
}

// the studio admin api, through the backoffice session: what it does is checked against the rights of the
// signed-in user
const ADMIN_API = `/bo/api/proxy${STUDIO_ADMIN_PATH}`;

export function localBackend() {
  return {
    run: (name, wsId, input) => {
      const route = routeOf(name, wsId, input);
      return request(route.method, `${ADMIN_API}${route.path}`, route.body);
    },
    // the version of the api, and what the gateway offers around the studio (`integrations`)
    info: () => api.get(`${ADMIN_API}/_info`),
    // a workspace of the Threat Studio per workspace, claiming its route (see lib/threatstudio.js)
    threatStudio: threatStudioFor({ prefix: 'ai_studio', product: 'AI Studio', metadata: 'ai_studio_workspace' }),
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
    catalog: () => api.get(`${ADMIN_API}/catalog`),
    // the free offers for who has no workspace yet: `start` opens one with the offer that needs no account
    freeOffers: {
      list: () => api.get(`${ADMIN_API}/free-offers`),
      start: (form) => api.post(`${ADMIN_API}/free-offers/_start`, form),
    },
    // the preferences of the backoffice user (the theme)
    // a json value: the api client sends a string body as it is, and `light` is no json
    prefs: { set: (key, value) => api.post(`/bo/api/me/preferences/${key}`, JSON.stringify(value)) },
    // the chat and the conversations of the signed-in user, served by the backoffice routes of the studio
    urls: {
      proxy: (wsId, path) => `${STUDIO_API}/workspaces/${wsId}/proxy${path}`,
      conversations: (wsId) => `${STUDIO_API}/workspaces/${wsId}/conversations`,
    },
  };
}
