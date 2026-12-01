import { useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Card, Empty, PageHeader, useAsync, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { AreaChart } from '../../components/charts';
import { itemsOf, scalarOf, seriesOf } from '../../lib/analytics';
import { fmtDate, fmtMs, fmtPercent } from '../../lib/format';
import { backend } from '../../lib/backend';
import { DataTable, mcpQuery, ObserveBar, QueryState, useObserve } from '../components/observe';

// whether the sources of the servers answer: each one is asked for its tools every minute
export function UptimePage() {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const observe = useObserve('uptime');
  const [running, setRunning] = useState(false);
  const state = useAsync(async () => {
    const q = (id, opts = {}) => mcpQuery(workspace.id, id, { period: observe.period, ...opts });
    const [availability, status, latency, availabilityTs, incidents] = await Promise.all([
      q('cloudapim_mcp_probes_availability'),
      q('cloudapim_mcp_probes_status', { params: { top_n: 200 } }),
      q('cloudapim_mcp_probes_latency_over_time'),
      q('cloudapim_mcp_probes_availability_over_time'),
      q('cloudapim_mcp_probes_incidents', { params: { top_n: 50 } }),
    ]);
    return { availability, status, latency, availabilityTs, incidents };
  }, [workspace.id, observe.period]);
  const d = state.data;
  const sources = d ? itemsOf(d.status) : [];
  const run = () => {
    setRunning(true);
    backend
      .run('probes.run', workspace.id)
      .then((results) => {
        const down = results.filter((r) => !r.ok);
        if (down.length === 0) toast.success(`${results.length} source${results.length === 1 ? '' : 's'} answered`);
        else toast.error(`${down.map((r) => r.target_name).join(', ')} did not answer`);
        state.reload();
      })
      .catch(toast.error)
      .finally(() => setRunning(false));
  };
  return (
    <div className="content wide">
      <PageHeader title="Uptime" description="Whether the MCP servers and APIs behind your servers answer: each source is asked for its tools every minute.">
        <ObserveBar workspace={workspace} observe={{ ...observe, setServer: () => {} }} loading={state.loading} loadedAt={state.loadedAt} onRefresh={state.reload} />
        {can('config:write') && (
          <button className="btn" disabled={running} onClick={run}>
            <Icon name="activity" />
            {running ? 'Probing…' : 'Check now'}
          </button>
        )}
      </PageHeader>
      <QueryState state={state} empty={d && sources.length === 0 ? <Empty title="No probe yet">The sources of the workspace are probed every minute, from the first one you add.</Empty> : null}>
        {d && (
          <div className="stack">
            <div className="status-bar">
              {sources.map((s) => (
                <div key={s.source} className={`status-pill ${s.up ? 'up' : 'down'}`} title={s.last_error || ''}>
                  <span className="dot" />
                  {s.name}
                </div>
              ))}
            </div>
            <div className="grid cols-3">
              {sources.map((s) => (
                <div key={s.source} className={`card uptime-card ${s.up ? 'up' : 'down'}`}>
                  <div className="row between">
                    <strong className="truncate">{s.name}</strong>
                    {s.up ? <Badge kind="positive">up</Badge> : <Badge kind="negative">down</Badge>}
                  </div>
                  <div className="uptime-value">{fmtPercent(s.availability_pct / 100)}</div>
                  <div className="faint small">
                    {s.checks} checks · {s.failures} failed · {fmtMs(s.avg_ms)} avg · {s.tools ?? '—'} tools
                  </div>
                  <div className="faint small">last check {s.last_check ? fmtDate(s.last_check) : '—'}</div>
                  {!s.up && s.last_error && <div className="alert error small">{s.last_error}</div>}
                </div>
              ))}
            </div>
            <div className="grid cols-2">
              <Card title={`Availability · ${fmtPercent(scalarOf(d.availability))}`}>
                <AreaChart series={seriesOf(d.availabilityTs)} bucket={d.availabilityTs.meta && d.availabilityTs.meta.bucket} format={(v) => fmtPercent(v)} height={200} />
              </Card>
              <Card title="Latency">
                <AreaChart series={seriesOf(d.latency)} bucket={d.latency.meta && d.latency.meta.bucket} format={fmtMs} height={200} />
              </Card>
            </div>
            <Card title="Incidents" description="The last probes that failed.">
              <DataTable items={itemsOf(d.incidents)} empty="No incident in this period" columns={[['time', 'Time'], ['source', 'Source'], ['error', 'Error'], ['ms', 'ms']]} />
            </Card>
          </div>
        )}
      </QueryState>
    </div>
  );
}
