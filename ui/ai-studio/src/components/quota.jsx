import { useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, useToast } from './ui';
import { backend } from '../lib/backend';
import { fmtUntil } from '../lib/format';
import { limitOf } from '../lib/freeoffers';

// A provider whose limit is reached: when it starts again, and a way not to wait for it
export function QuotaLimit({ connection, onRetry }) {
  const { workspace } = useWorkspace();
  const write = useCan()('config:write');
  const toast = useToast();
  const [busy, setBusy] = useState(false);
  const limit = limitOf(connection.exhausted);
  if (!limit) return null;
  const retry = () => {
    setBusy(true);
    backend
      .run('providers.retryQuota', workspace.id, { cid: connection.id })
      .then(() => {
        toast.success(`${connection.name} is asked again by the next call`);
        onRetry();
      })
      .catch(toast.error)
      .finally(() => setBusy(false));
  };
  const what = limit.models.length === 0 ? 'Limit reached' : limit.models.length === 1 ? `Limit of ${limit.models[0]} reached` : `Limit of ${limit.models.length} models reached`;
  return (
    <div className="small quota-limit">
      <Badge kind="warning" title={limit.models.length > 1 ? limit.models.join(', ') : 'The other providers of a router, a load balancer or a fallback answer meanwhile'}>
        {what}
      </Badge>
      <span className="muted">
        {limit.guess ? 'Next try:' : 'Back:'} {fmtUntil(limit.until)}
      </span>
      {write && (
        <button className="link" disabled={busy} onClick={retry}>
          Try again now
        </button>
      )}
    </div>
  );
}
