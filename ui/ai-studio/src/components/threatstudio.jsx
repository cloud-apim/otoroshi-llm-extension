import { useState } from 'react';
import { Badge, Card, useAsync, useToast } from './ui';
import { Icon } from './icons';
import { backend } from '../lib/backend';
import { platform } from '../lib/platform';

// The Threat Studio is offered when the edition allows it (`platform.features.threat_studio`, with the calls of
// `backend.threatStudio`) and the gateway has it (the WAF extension, `integrations` of the info of the studio api)
export const threatStudioOn = (info) =>
  !!(platform.features && platform.features.threat_studio && backend.threatStudio && info && info.integrations && info.integrations.threat_studio);

/**
 * The route of the workspace under the Threat Studio: the button that covers it, then the way to its workspace in
 * the Threat Studio, where its attacks, incidents, bans and rules are.
 */
export function ThreatStudioCard({ workspace, canWrite }) {
  const toast = useToast();
  const [busy, setBusy] = useState(false);
  const rule = useAsync(() => backend.threatStudio.get(workspace), [workspace.id]);
  const covered = !!rule.data;
  const cover = () => {
    setBusy(true);
    backend.threatStudio
      .cover(workspace)
      .then(() => {
        toast.success('The Threat Studio covers the route of this workspace');
        rule.reload();
      })
      .catch(toast.error)
      .finally(() => setBusy(false));
  };
  return (
    <Card
      title="Threat Studio"
      description="WAF, bots, IP reputation, attacks and incident response on the route of this workspace, from the Threat Studio of the WAF extension. Nothing is put on the route: what is enforced is set in the Threat Studio."
      actions={rule.loading && !rule.data ? null : covered ? <Badge kind="positive" dot>Covered</Badge> : <Badge dot>Not covered</Badge>}
    >
      <div className="row">
        {covered ? (
          <a className="btn" href={backend.threatStudio.url(workspace)}>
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
