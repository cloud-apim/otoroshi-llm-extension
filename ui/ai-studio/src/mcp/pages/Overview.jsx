import { useCan, useWorkspace } from '../App';
import { Badge, Card, Empty, PageHeader, useAsync } from '../../components/ui';
import { AreaChart } from '../../components/charts';
import { Kpi } from '../../components/usage';
import { compareOf, itemsOf, scalarOf, seriesOf, totalPoints } from '../../lib/analytics';
import { fmtDate, fmtMs, fmtNumber, fmtPercent } from '../../lib/format';
import { backend } from '../../lib/backend';
import { Link, useRouter } from '../../lib/router';
import { barsOf, Donut, HBars, mcpQuery, ObserveBar, useObserve } from '../components/observe';

const SERVED = { side: 'server' };
const fmtRate = (v) => fmtPercent(v);
const bucketOf = (res) => res && res.meta && res.meta.bucket;

function GetStarted() {
  return (
    <Card title="Get started" description="Three steps from nothing to an MCP server your assistants can call.">
      <ol className="steps">
        <li>
          <strong>Bring your tools.</strong> Point at an MCP server you already run, an OpenAPI spec, or describe HTTP calls as tools.
        </li>
        <li>
          <strong>Publish a server.</strong> Pick the tools it exposes, protect it with API keys or OAuth2, and get its URL.
        </li>
        <li>
          <strong>Test it.</strong> Call its tools one by one, or chat with a model that uses them.
        </li>
      </ol>
    </Card>
  );
}

// the servers of the workspace and the sources behind them, at a glance: what answers, what does not
function StatusStrip({ servers, sources }) {
  const { workspace } = useWorkspace();
  return (
    <div className="card stack tight">
      <div className="row between">
        <span className="label-small">Servers</span>
        <Link className="small" to={`/workspaces/${workspace.id}/servers`}>
          All the servers
        </Link>
      </div>
      <div className="status-bar">
        {servers.map((s) => (
          <Link key={s.id} to={`/workspaces/${workspace.id}/servers/${s.id}`} className={`status-pill ${s.enabled && s.route_enabled ? 'up' : 'down'}`} title={s.url}>
            <span className="dot" />
            {s.name}
            <span className="faint">· {s.auth.mode === 'oauth' ? 'OAuth2' : s.auth.mode === 'public' ? 'public' : 'keys'}</span>
          </Link>
        ))}
      </div>
      {sources.length > 0 && (
        <>
          <div className="row between" style={{ marginTop: 6 }}>
            <span className="label-small">Sources</span>
            <Link className="small" to={`/workspaces/${workspace.id}/uptime`}>
              Uptime
            </Link>
          </div>
          <div className="status-bar">
            {sources.map((s) => (
              <div key={s.source} className={`status-pill ${s.up ? 'up' : 'down'}`} title={s.last_error || `${fmtPercent(s.availability_pct / 100)} available`}>
                <span className="dot" />
                {s.name}
                <span className="faint">· {fmtPercent(s.availability_pct / 100)}</span>
              </div>
            ))}
          </div>
        </>
      )}
    </div>
  );
}

export function OverviewPage() {
  const { workspace } = useWorkspace();
  const can = useCan();
  const { navigate } = useRouter();
  const observe = useObserve('overview');
  const servers = useAsync(() => backend.run('servers.list', workspace.id), [workspace.id]);
  const canObserve = can('activity:read');
  const state = useAsync(async () => {
    if (!canObserve) return null;
    const q = (id, opts = {}) => mcpQuery(workspace.id, id, { period: observe.period, server: observe.server, ...opts }).catch(() => null);
    const [calls, toolCalls, errorRate, p95, upstream, sessions, overTime, byTool, topTools, byClient, slowest, probes, alerts] = await Promise.all([
      q('cloudapim_mcp_calls_total', { params: SERVED, compare: true }),
      q('cloudapim_mcp_tool_calls_total', { params: SERVED, compare: true }),
      q('cloudapim_mcp_error_rate', { params: SERVED, compare: true }),
      q('cloudapim_mcp_latency_p95', { params: SERVED, compare: true }),
      q('cloudapim_mcp_calls_total', { params: { side: 'client' }, compare: true }),
      q('cloudapim_mcp_distinct_sessions', { compare: true }),
      q('cloudapim_mcp_calls_over_time', { params: SERVED }),
      q('cloudapim_mcp_calls_by_tool_over_time', { params: { ...SERVED, top_n: 6 } }),
      q('cloudapim_mcp_top_tools', { params: { ...SERVED, top_n: 10 } }),
      q('cloudapim_mcp_by_client'),
      q('cloudapim_mcp_slowest_tools', { params: { ...SERVED, top_n: 10 } }),
      q('cloudapim_mcp_probes_status', { params: { top_n: 200 } }),
      backend.run('alerts.history', workspace.id).catch(() => []),
    ]);
    return { calls, toolCalls, errorRate, p95, upstream, sessions, overTime, byTool, topTools, byClient, slowest, probes, alerts };
  }, [workspace.id, observe.period, observe.server, canObserve]);
  const list = servers.data || [];
  const d = state.data;
  // an alert fired in the last hour is still on
  const active = d ? (d.alerts || []).filter((a) => Date.now() - new Date(a['@timestamp']).getTime() < 3600 * 1000) : [];
  return (
    <div className="content wide">
      <PageHeader title={workspace.name} description={workspace.description || 'The MCP servers of this workspace, their activity and their health.'}>
        {canObserve && list.length > 0 && <ObserveBar workspace={workspace} observe={observe} loading={state.loading} loadedAt={state.loadedAt} onRefresh={state.reload} />}
      </PageHeader>
      {servers.data && list.length === 0 && <GetStarted />}
      {list.length > 0 && <StatusStrip servers={list} sources={d && d.probes ? itemsOf(d.probes) : []} />}
      {d && list.length > 0 && (
        <div className="stack">
          <div className="grid cols-3 kpis">
            <div className={`card tight kpi clickable ${active.length > 0 ? 'alerting' : ''}`} onClick={() => navigate(`/workspaces/${workspace.id}/alerts`)}>
              <div className="label">Alerts in the last hour</div>
              <div className="value">{active.length}</div>
              <div className="faint small">{active.length > 0 ? active.map((a) => a.alertName).filter(Boolean).slice(0, 2).join(', ') : 'all quiet'}</div>
            </div>
            <Kpi label="MCP requests" value={scalarOf(d.calls)} previous={compareOf(d.calls)} format={fmtNumber} points={totalPoints(d.overTime)} />
            <Kpi label="Tool calls" value={scalarOf(d.toolCalls)} previous={compareOf(d.toolCalls)} format={fmtNumber} points={[]} />
            <Kpi label="Failure rate" value={scalarOf(d.errorRate)} previous={compareOf(d.errorRate)} format={fmtRate} points={[]} inverse />
            <Kpi label="p95 latency" value={scalarOf(d.p95)} previous={compareOf(d.p95)} format={fmtMs} points={[]} inverse />
            <Kpi label="Upstream calls" value={scalarOf(d.upstream)} previous={compareOf(d.upstream)} format={fmtNumber} points={[]} />
          </div>
          {scalarOf(d.calls) === 0 ? (
            <div className="card">
              <Empty title="No call in this period">Connect a client to one of the servers, or try its tools in the playground or the chat.</Empty>
            </div>
          ) : (
            <>
              <Card title="Tool calls by tool">
                <AreaChart series={seriesOf(d.byTool)} bucket={bucketOf(d.byTool)} format={fmtNumber} height={220} />
              </Card>
              <div className="grid cols-3">
                <Card title="Top tools">
                  <HBars items={barsOf(d.topTools)} />
                </Card>
                <Card title="Slowest tools" description="Average duration of a call.">
                  <HBars items={barsOf(d.slowest)} format={fmtMs} />
                </Card>
                <Card title="Clients" description={scalarOf(d.sessions) > 0 ? `${fmtNumber(scalarOf(d.sessions))} ChatGPT conversations` : 'Claude, ChatGPT, Cursor, VS Code…'}>
                  <Donut items={barsOf(d.byClient)} />
                </Card>
              </div>
            </>
          )}
          {(d.alerts || []).length > 0 && (
            <Card title="Last alerts">
              <table className="table compact">
                <tbody>
                  {(d.alerts || []).slice(0, 5).map((h, idx) => (
                    <tr key={h['@id'] || idx}>
                      <td className="small">{fmtDate(h['@timestamp'])}</td>
                      <td>
                        <strong>{h.alertName}</strong>
                      </td>
                      <td>
                        <Badge kind={h.severity === 'critical' ? 'negative' : 'warning'}>{h.severity}</Badge>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </Card>
          )}
        </div>
      )}
    </div>
  );
}
