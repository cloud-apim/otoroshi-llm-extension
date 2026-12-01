import { useState } from 'react';
import { Badge, Card, useAsync, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { request } from '../../lib/api';

// The Threat Studio of the WAF extension, called through the backoffice with the rights of the signed-in user: its
// rule claiming the routes of a workspace is the workspace of the Threat Studio. Nothing is put on the routes.
const THREAT_STUDIO_API = '/bo/api/proxy/api/extensions/cloud-apim/extensions/waf/studio';

export const threatStudioRuleOf = (workspace) => `mcp_studio_${workspace.id}`;

export function ThreatStudioCard({ workspace, canWrite }) {
  const toast = useToast();
  const id = threatStudioRuleOf(workspace);
  const [busy, setBusy] = useState(false);
  const rule = useAsync(
    () =>
      request('GET', `${THREAT_STUDIO_API}/workspaces/${encodeURIComponent(id)}`).catch((e) => {
        if (e.status === 404) return null;
        throw e;
      }),
    [id]
  );
  const cover = () => {
    setBusy(true);
    request('POST', `${THREAT_STUDIO_API}/workspaces`, {
      id,
      name: `MCP Studio - ${workspace.name}`,
      targets: [{ path: '$.metadata.mcp_studio_workspace', value: workspace.id }],
      // monitoring first: nothing is blocked until it is armed in the Threat Studio
      preset: { gate: true, bots: true, reputation: true, reputation_mode: 'monitor', response: true },
    })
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
          <a className="btn" href={`/extensions/cloud-apim/threat-studio/workspaces/${encodeURIComponent(id)}/overview`}>
            <Icon name="shield" />
            Open its workspace in the Threat Studio
          </a>
        ) : (
          canWrite && (
            <button className="btn primary" disabled={busy || rule.loading} onClick={cover}>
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
