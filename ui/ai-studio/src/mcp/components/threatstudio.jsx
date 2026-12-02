import { useState } from 'react';
import { Badge, Card, useAsync, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { threatStudioFor } from '../../lib/threatstudio';

// one workspace of the Threat Studio per workspace of MCP Studio, claiming the routes of its servers: it follows its
// name, and goes with it
export const threatStudio = threatStudioFor({ prefix: 'mcp_studio', product: 'MCP Studio', metadata: 'mcp_studio_workspace' });

export const threatStudioRuleOf = (workspace) => threatStudio.idOf(workspace);

function useThreatWorkspace(workspace) {
  return useAsync(() => threatStudio.get(workspace), [threatStudio.idOf(workspace)]);
}

const cover = (workspace) => threatStudio.cover(workspace);

const threatWorkspaceUrl = (workspace, page = 'overview') => threatStudio.url(workspace, page);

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
