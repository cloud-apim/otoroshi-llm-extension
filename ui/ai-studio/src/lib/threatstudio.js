import { request } from './api';

// The Threat Studio of the WAF extension, called through the backoffice with the rights of the signed-in user. A
// workspace of a studio is covered by a workspace of the Threat Studio of its own, whose rule claims the routes
// carrying the metadata of that workspace: nothing is put on the routes.
const THREAT_STUDIO_API = '/bo/api/proxy/api/extensions/cloud-apim/extensions/waf/studio';

// `prefix` makes the id of the workspace of the Threat Studio, `product` its name, `metadata` the metadata of the
// routes naming the workspace of the studio
export function threatStudioFor({ prefix, product, metadata }) {
  const idOf = (workspace) => `${prefix}_${workspace.id}`;
  const workspaceApi = (workspace, sub = '') => `${THREAT_STUDIO_API}/workspaces/${encodeURIComponent(idOf(workspace))}${sub}`;
  const nameOf = (name) => `${product} - ${name}`;
  return {
    idOf,
    // the workspace of the Threat Studio covering this one, null when there is none
    get: (workspace) =>
      request('GET', workspaceApi(workspace)).catch((e) => {
        if (e.status === 404) return null;
        throw e;
      }),
    cover: (workspace) =>
      request('POST', `${THREAT_STUDIO_API}/workspaces`, {
        id: idOf(workspace),
        name: nameOf(workspace.name),
        targets: [{ path: `$.metadata.${metadata}`, value: workspace.id }],
        // the IP reputation only watches at first, and no WAF config runs: what is enforced is set in the Threat Studio
        preset: { gate: true, bots: true, reputation: true, reputation_mode: 'monitor', response: true },
      }),
    // it follows the name of the workspace, and goes with it
    rename: (workspace, name) => request('PATCH', workspaceApi(workspace), { name: nameOf(name) }).catch(() => null),
    remove: (workspace) => request('DELETE', workspaceApi(workspace)).catch(() => null),
    // where addresses are, from the geolocation and network databases of the Threat Studio (null: not covered)
    geo: (workspace, ips) =>
      request('POST', workspaceApi(workspace, '/reputation/_geo'), { ips }).catch((e) => {
        if (e.status === 404 || e.status === 403) return null;
        throw e;
      }),
    // its pages in the Threat Studio, served by the backoffice
    url: (workspace, page = 'overview') => `/extensions/cloud-apim/threat-studio/workspaces/${encodeURIComponent(idOf(workspace))}/${page}`,
  };
}
