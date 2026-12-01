import { useState } from 'react';
import { Badge, Card, useAsync, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { request } from '../../lib/api';

// The Threat Studio of the WAF extension, called through the backoffice with the rights of the signed-in user: its
// rule claiming the routes of a workspace is the workspace of the Threat Studio. Nothing is put on the routes.
const THREAT_STUDIO_API = '/bo/api/proxy/api/extensions/cloud-apim/extensions/waf/studio';

export const threatStudioRuleOf = (workspace) => `mcp_studio_${workspace.id}`;

// one workspace of the Threat Studio per workspace of MCP Studio: it follows its name, and goes with it
export const threatStudio = {
  // where addresses are, from the geolocation and network databases of the Threat Studio (null: not covered)
  geo: (workspace, ips) =>
    request('POST', `${THREAT_STUDIO_API}/workspaces/${encodeURIComponent(threatStudioRuleOf(workspace))}/reputation/_geo`, { ips }).catch((e) => {
      if (e.status === 404 || e.status === 403) return null;
      throw e;
    }),
  rename: (workspace, name) => request('PATCH', `${THREAT_STUDIO_API}/workspaces/${encodeURIComponent(threatStudioRuleOf(workspace))}`, { name: `MCP Studio - ${name}` }).catch(() => null),
  remove: (workspace) => request('DELETE', `${THREAT_STUDIO_API}/workspaces/${encodeURIComponent(threatStudioRuleOf(workspace))}`).catch(() => null),
};

function useThreatWorkspace(workspace) {
  const id = threatStudioRuleOf(workspace);
  return useAsync(
    () =>
      request('GET', `${THREAT_STUDIO_API}/workspaces/${encodeURIComponent(id)}`).catch((e) => {
        if (e.status === 404) return null;
        throw e;
      }),
    [id]
  );
}

function cover(workspace) {
  return request('POST', `${THREAT_STUDIO_API}/workspaces`, {
    id: threatStudioRuleOf(workspace),
    name: `MCP Studio - ${workspace.name}`,
    targets: [{ path: '$.metadata.mcp_studio_workspace', value: workspace.id }],
    // monitoring first: nothing is blocked until it is armed in the Threat Studio
    preset: { gate: true, bots: true, reputation: true, reputation_mode: 'monitor', response: true },
  });
}

const threatWorkspaceUrl = (workspace, page = 'overview') => `/extensions/cloud-apim/threat-studio/workspaces/${encodeURIComponent(threatStudioRuleOf(workspace))}/${page}`;

/**
 * The way to the Threat Studio from a page of the studio: its workspace for this one, for the deeper view (incidents,
 * bans, rules, bots), or the button that creates it.
 */
export function ThreatStudioLink({ workspace, canWrite, page = 'overview' }) {
  const toast = useToast();
  const [busy, setBusy] = useState(false);
  const rule = useThreatWorkspace(workspace);
  if (rule.loading && !rule.data) return null;
  if (rule.data)
    return (
      <a className="btn sm" href={threatWorkspaceUrl(workspace, page)}>
        <Icon name="shield" />
        More in the Threat Studio
      </a>
    );
  if (!canWrite || rule.error) return null;
  return (
    <button
      className="btn sm"
      disabled={busy}
      onClick={() => {
        setBusy(true);
        cover(workspace)
          .then(() => {
            toast.success('The Threat Studio covers the servers of this workspace');
            rule.reload();
          })
          .catch(toast.error)
          .finally(() => setBusy(false));
      }}
    >
      <Icon name="shield" />
      {busy ? 'Covering…' : 'Cover with the Threat Studio'}
    </button>
  );
}

export function ThreatStudioCard({ workspace, canWrite }) {
  const toast = useToast();
  const id = threatStudioRuleOf(workspace);
  const [busy, setBusy] = useState(false);
  const rule = useThreatWorkspace(workspace);
  const coverIt = () => {
    setBusy(true);
    cover(workspace)
      .then(() => {
        toast.success('The Threat Studio covers the servers of this workspace');
        rule.reload();
      })
      .catch(toast.error)
      .finally(() => setBusy(false));
  };
  const covered = !!rule.data;
  return (
    <Card
      title="Threat Studio"
      description="WAF, bots, IP reputation, attacks and incident response for every server of the workspace, from the Threat Studio of the WAF extension."
      actions={covered ? <Badge kind="positive" dot>Covered</Badge> : <Badge dot>Not covered</Badge>}
    >
      <div className="row">
        {covered ? (
          <a className="btn" href={threatWorkspaceUrl(workspace)}>
            <Icon name="shield" />
            Open its workspace in the Threat Studio
          </a>
        ) : (
          canWrite && (
            <button className="btn primary" disabled={busy || rule.loading} onClick={coverIt}>
              <Icon name="shield" />
              {busy ? 'Covering…' : 'Cover this workspace'}
            </button>
          )
        )}
        {rule.error && <span className="faint small">{rule.error.message}</span>}
      </div>
    </Card>
  );
}
