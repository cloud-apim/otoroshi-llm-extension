import { useWorkspace } from '../App';
import { Card, PageHeader, useAsync } from '../../components/ui';
import { Icon } from '../../components/icons';
import { StackedBars } from '../../components/charts';
import { itemsOf, periodLabelOf, scalarOf, seriesOf } from '../../lib/analytics';
import { fmtDate, fmtInt, fmtMs, fmtNumber, fmtPercent } from '../../lib/format';
import { barsOf, DataTable, Donut, HBars, mcpQuery, ObserveBar, QueryState, useObserve } from '../components/observe';

// A report of a period, to print or save as a PDF: what happened, for whom, how reliably, and what was stopped.
export function ReportPage() {
  const { workspace, info } = useWorkspace();
  const observe = useObserve('report', '30d');
  const threatStudio = !!(info && info.integrations && info.integrations.threat_studio);
  const state = useAsync(async () => {
    const q = (id, opts = {}) => mcpQuery(workspace.id, id, { period: observe.period, server: observe.server, ...opts });
    const served = { side: 'server' };
    const [calls, toolCalls, errorRate, p95, users, clients, overTime, topTools, byClient, perf, security] = await Promise.all([
      q('cloudapim_mcp_calls_total', { params: served }),
      q('cloudapim_mcp_tool_calls_total', { params: served }),
      q('cloudapim_mcp_error_rate', { params: served }),
      q('cloudapim_mcp_latency_p95', { params: served }),
      q('cloudapim_mcp_distinct_users', { params: served }),
      q('cloudapim_mcp_distinct_clients'),
      q('cloudapim_mcp_calls_over_time', { params: served }),
      q('cloudapim_mcp_top_tools', { params: { ...served, top_n: 10 } }),
      q('cloudapim_mcp_by_client'),
      q('cloudapim_mcp_tools_performance', { params: { ...served, top_n: 15 } }),
      threatStudio ? Promise.all([q('cloudapim_security_events_total'), q('cloudapim_security_enforced_total'), q('cloudapim_security_top_sources', { params: { top_n: 5 } })]).catch(() => null) : Promise.resolve(null),
    ]);
    return { calls, toolCalls, errorRate, p95, users, clients, overTime, topTools, byClient, perf, security };
  }, [workspace.id, observe.period, observe.server, threatStudio]);
  const d = state.data;
  const rate = d ? scalarOf(d.errorRate) : 0;
  return (
    <div className="content report">
      <div className="no-print">
        <PageHeader title="Report" description="A summary of a period, to print or save as a PDF.">
          <ObserveBar workspace={workspace} observe={observe} loading={state.loading} loadedAt={state.loadedAt} onRefresh={state.reload} />
          <button className="btn primary" onClick={() => window.print()}>
            <Icon name="download" />
            Print or save as PDF
          </button>
        </PageHeader>
      </div>
      <QueryState state={state}>
        {d && (
          <div className="stack report-body">
            <div className="report-head">
              <h1>{workspace.name}</h1>
              <div className="muted">MCP activity, {periodLabelOf(observe.period).toLowerCase()} · generated {fmtDate(Date.now())}</div>
            </div>
            <Card title="Summary">
              <div className="grid cols-3 report-figures">
                <div><div className="value">{fmtNumber(scalarOf(d.calls))}</div><div className="label">MCP requests</div></div>
                <div><div className="value">{fmtNumber(scalarOf(d.toolCalls))}</div><div className="label">tool calls</div></div>
                <div><div className={`value ${rate > 0.05 ? 'negative' : rate < 0.01 ? 'positive' : ''}`}>{fmtPercent(1 - rate)}</div><div className="label">success rate</div></div>
                <div><div className="value">{fmtMs(scalarOf(d.p95))}</div><div className="label">p95 latency</div></div>
                <div><div className="value">{fmtInt(scalarOf(d.users))}</div><div className="label">users</div></div>
                <div><div className="value">{fmtInt(scalarOf(d.clients))}</div><div className="label">MCP clients</div></div>
              </div>
            </Card>
            <Card title="Trend">
              <StackedBars series={seriesOf(d.overTime)} bucket={d.overTime.meta && d.overTime.meta.bucket} format={fmtNumber} height={200} />
            </Card>
            <div className="grid cols-2">
              <Card title="Most used tools">
                <HBars items={barsOf(d.topTools)} />
              </Card>
              <Card title="Clients">
                <Donut items={barsOf(d.byClient)} />
              </Card>
            </div>
            <Card title="Reliability">
              <DataTable
                items={itemsOf(d.perf)}
                columns={[
                  ['tool', 'Tool', (r) => <span className="mono">{r.tool}</span>],
                  ['calls', 'Calls', (r) => fmtInt(r.calls)],
                  ['failure_rate_pct', 'Failure rate', (r) => `${r.failure_rate_pct}%`],
                  ['p50_ms', 'p50', (r) => fmtMs(r.p50_ms)],
                  ['p95_ms', 'p95', (r) => fmtMs(r.p95_ms)],
                ]}
              />
            </Card>
            {d.security && (
              <Card title="Security">
                <div className="grid cols-2">
                  <div className="report-figures">
                    <div><div className="value">{fmtNumber(scalarOf(d.security[0]))}</div><div className="label">threat decisions</div></div>
                    <div><div className="value">{fmtNumber(scalarOf(d.security[1]))}</div><div className="label">enforced</div></div>
                  </div>
                  <HBars items={barsOf(d.security[2])} empty="No threat source" />
                </div>
              </Card>
            )}
          </div>
        )}
      </QueryState>
    </div>
  );
}
