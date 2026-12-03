import { useEffect, useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Card, Empty, PageHeader, Tabs, useAsync } from '../../components/ui';
import { AreaChart, StackedBars } from '../../components/charts';
import { Kpi } from '../../components/usage';
import { compareOf, itemsOf, scalarOf, seriesOf, totalPoints } from '../../lib/analytics';
import { fmtDate, fmtInt, fmtMs, fmtNumber, fmtPercent } from '../../lib/format';
import { useQueryState, useRouter } from '../../lib/router';
import { barsOf, DataTable, Donut, HBars, mcpQuery, ObserveBar, QueryState, useObserve } from '../components/observe';
import { ThreatStudioLink } from '../components/threatstudio';
import { ClientAddresses, GatewayRequests, SecurityDecisions, WafTrail } from '../components/events';

const fmtRate = (v) => fmtPercent(v);
const bucketOf = (res) => res && res.meta && res.meta.bucket;

// the queries of a page, run together, again when the period, the server or a refresh asks for it
function useQueries(workspace, observe, queries, { needsServer = false } = {}) {
  return useAsync(async () => {
    if (needsServer && !observe.server) return null;
    const entries = await Promise.all(
      Object.entries(queries).map(([k, [id, opts = {}]]) =>
        mcpQuery(workspace.id, id, { period: observe.period, server: observe.server, ...opts, filters: { ...observe.filters, ...(opts.filters || {}) } }).then((r) => [k, r])
      )
    );
    return Object.fromEntries(entries);
  }, [workspace.id, observe.period, observe.server, observe.apikey]);
}

// the dashboards of the activity, as tabs of one page: the server and the period picked stay from one to the other
export const ACTIVITY_TABS = [
  { value: 'overview', label: 'Overview' },
  { value: 'tools', label: 'Tools' },
  { value: 'consumers', label: 'Clients & users' },
  { value: 'upstreams', label: 'Upstreams' },
  { value: 'gateway', label: 'Gateway' },
  { value: 'security', label: 'Security' },
];

function Header({ tab, description, observe, state, serverRequired }) {
  const { workspace } = useWorkspace();
  return (
    <>
      <PageHeader title="Activity" description={description}>
        <ObserveBar workspace={workspace} observe={observe} loading={state.loading} loadedAt={state.loadedAt} onRefresh={state.reload} serverRequired={serverRequired} />
      </PageHeader>
      <div className="observe-tabs">
        <Tabs tabs={ACTIVITY_TABS} value={tab} onChange={(t) => observe.setQuery({ tab: t === 'overview' ? null : t })} />
      </div>
    </>
  );
}

const TAB_PAGES = {
  overview: () => ActivityOverview,
  tools: () => ToolStatsPage,
  consumers: () => ConsumersPage,
  upstreams: () => UpstreamsPage,
  gateway: () => GatewayPage,
  security: () => SecurityPage,
};

export function ActivityPage() {
  const [query] = useQueryState();
  const tab = TAB_PAGES[query.tab] ? query.tab : 'overview';
  const Page = TAB_PAGES[tab]();
  return <Page key={tab} />;
}

// the dashboards had pages of their own: their addresses open their tab
export function activityTab(tab) {
  return function ActivityTabRedirect() {
    const { workspace } = useWorkspace();
    const { navigate } = useRouter();
    useEffect(() => {
      const qs = new URLSearchParams(window.location.search);
      qs.set('tab', tab);
      navigate(`/workspaces/${workspace.id}/activity?${qs.toString()}`, { replace: true });
    }, [workspace.id, navigate]);
    return null;
  };
}

const SERVED = { side: 'server' };

function ActivityOverview() {
  const { workspace } = useWorkspace();
  const observe = useObserve('activity');
  const state = useQueries(workspace, observe, {
    calls: ['cloudapim_mcp_calls_total', { params: SERVED, compare: true }],
    toolCalls: ['cloudapim_mcp_tool_calls_total', { params: SERVED, compare: true }],
    errorRate: ['cloudapim_mcp_error_rate', { params: SERVED, compare: true }],
    p95: ['cloudapim_mcp_latency_p95', { params: SERVED, compare: true }],
    users: ['cloudapim_mcp_distinct_users', { params: SERVED, compare: true }],
    clients: ['cloudapim_mcp_distinct_clients', { compare: true }],
    overTime: ['cloudapim_mcp_calls_over_time', { params: SERVED }],
    byTool: ['cloudapim_mcp_calls_by_tool_over_time', { params: { ...SERVED, top_n: 6 } }],
    topTools: ['cloudapim_mcp_top_tools', { params: { ...SERVED, top_n: 10 } }],
    byClient: ['cloudapim_mcp_by_client'],
    failing: ['cloudapim_mcp_failing_tools', { params: { ...SERVED, top_n: 10 } }],
    slowest: ['cloudapim_mcp_slowest_tools', { params: { ...SERVED, top_n: 10 } }],
    byMethod: ['cloudapim_mcp_by_method', { params: SERVED }],
    servers: ['cloudapim_mcp_top_servers', { params: { top_n: 10 } }],
  });
  const d = state.data;
  const served = d ? scalarOf(d.calls) : 0;
  return (
    <div className="content wide">
      <Header tab="overview" description="What the servers of the workspace served, to whom, and how well." observe={observe} state={state} />
      <QueryState state={state} empty={d && served === 0 ? <Empty title="No call in this period">Connect a client to one of the servers, or call its tools from the playground: every call shows up here.</Empty> : null}>
        {d && (
          <div className="stack">
            <div className="grid cols-3 kpis">
              <Kpi label="MCP requests" value={served} previous={compareOf(d.calls)} format={fmtNumber} points={totalPoints(d.overTime)} />
              <Kpi label="Tool calls" value={scalarOf(d.toolCalls)} previous={compareOf(d.toolCalls)} format={fmtNumber} points={[]} />
              <Kpi label="Failure rate" value={scalarOf(d.errorRate)} previous={compareOf(d.errorRate)} format={fmtRate} points={[]} inverse />
              <Kpi label="p95 latency" value={scalarOf(d.p95)} previous={compareOf(d.p95)} format={fmtMs} points={[]} inverse />
              <Kpi label="Users" value={scalarOf(d.users)} previous={compareOf(d.users)} format={fmtNumber} points={[]} />
              <Kpi label="MCP clients" value={scalarOf(d.clients)} previous={compareOf(d.clients)} format={fmtNumber} points={[]} />
            </div>
            <Card title="Requests over time">
              <StackedBars series={seriesOf(d.overTime)} bucket={bucketOf(d.overTime)} format={fmtNumber} height={240} />
            </Card>
            <Card title="Tool calls by tool">
              <AreaChart series={seriesOf(d.byTool)} bucket={bucketOf(d.byTool)} format={fmtNumber} height={220} />
            </Card>
            <div className="grid cols-2">
              <Card title="Top tools">
                <HBars items={barsOf(d.topTools)} />
              </Card>
              <Card title="Clients" description="Claude, ChatGPT, Cursor, VS Code…, from what they say of themselves.">
                <Donut items={barsOf(d.byClient)} />
              </Card>
              <Card title="Failing tools">
                <HBars items={barsOf(d.failing)} empty="No failure in this period" />
              </Card>
              <Card title="Slowest tools" description="Average duration of a call.">
                <HBars items={barsOf(d.slowest)} format={fmtMs} />
              </Card>
              <Card title="Methods">
                <Donut items={barsOf(d.byMethod)} />
              </Card>
              {!observe.server && (
                <Card title="Servers">
                  <HBars items={barsOf(d.servers)} />
                </Card>
              )}
            </div>
          </div>
        )}
      </QueryState>
    </div>
  );
}

export function ToolStatsPage() {
  const { workspace } = useWorkspace();
  const observe = useObserve('tool-stats');
  const state = useQueries(workspace, observe, {
    perf: ['cloudapim_mcp_tools_performance', { params: { ...SERVED, top_n: 200 } }],
    pct: ['cloudapim_mcp_latency_percentiles_over_time', { params: SERVED }],
    errorRate: ['cloudapim_mcp_error_rate_over_time', { params: SERVED }],
    errors: ['cloudapim_mcp_top_errors', { params: { ...SERVED, top_n: 10 } }],
  });
  const d = state.data;
  return (
    <div className="content wide">
      <Header tab="tools" description="Calls, failures and latency of each tool: what to fix first." observe={observe} state={state} />
      <QueryState state={state}>
        {d && (
          <div className="stack">
            <Card title="Tools">
              <DataTable
                items={itemsOf(d.perf)}
                empty="No tool call in this period"
                columns={[
                  ['tool', 'Tool', (r) => <span className="mono">{r.tool}</span>],
                  ['calls', 'Calls', (r) => fmtInt(r.calls)],
                  ['failures', 'Protocol errors', (r) => fmtInt(r.failures)],
                  ['tool_errors', 'Tool errors', (r) => fmtInt(r.tool_errors)],
                  ['failure_rate_pct', 'Failure rate', (r) => `${r.failure_rate_pct}%`],
                  ['p50_ms', 'p50', (r) => fmtMs(r.p50_ms)],
                  ['p95_ms', 'p95', (r) => fmtMs(r.p95_ms)],
                  ['p99_ms', 'p99', (r) => fmtMs(r.p99_ms)],
                  ['users', 'Users', (r) => fmtInt(r.users)],
                ]}
              />
            </Card>
            <div className="grid cols-2">
              <Card title="Latency percentiles">
                <AreaChart series={seriesOf(d.pct)} bucket={bucketOf(d.pct)} format={fmtMs} height={220} />
              </Card>
              <Card title="Failure rate">
                <AreaChart series={seriesOf(d.errorRate)} bucket={bucketOf(d.errorRate)} format={fmtRate} height={220} />
              </Card>
            </div>
            <Card title="Most frequent errors">
              <HBars items={barsOf(d.errors)} empty="No error in this period" />
            </Card>
          </div>
        )}
      </QueryState>
    </div>
  );
}

export function ConsumersPage() {
  const { workspace } = useWorkspace();
  const observe = useObserve('consumers');
  const state = useQueries(workspace, observe, {
    clients: ['cloudapim_mcp_clients_table', { params: { top_n: 100 } }],
    users: ['cloudapim_mcp_users_table', { params: { ...SERVED, top_n: 100 } }],
    keys: ['cloudapim_mcp_apikeys_table', { params: { ...SERVED, top_n: 100 } }],
    byUser: ['cloudapim_mcp_calls_by_user_over_time', { params: { ...SERVED, top_n: 6 } }],
    sessions: ['cloudapim_mcp_sessions_table', { params: { top_n: 50 } }],
  });
  const { navigate } = useRouter();
  const d = state.data;
  const counted = [
    ['calls', 'Requests', (r) => fmtInt(r.calls)],
    ['tool_calls', 'Tool calls', (r) => fmtInt(r.tool_calls)],
    ['failures', 'Failures', (r) => fmtInt(r.failures)],
    ['avg_ms', 'Avg', (r) => fmtMs(r.avg_ms)],
  ];
  return (
    <div className="content wide">
      <Header tab="consumers" description="Who calls the servers: the assistants, the people behind them, the API keys." observe={observe} state={state} />
      <QueryState state={state}>
        {d && (
          <div className="stack">
            <Card title="MCP clients">
              <DataTable items={itemsOf(d.clients)} columns={[['client', 'Client'], ['users', 'Users', (r) => fmtInt(r.users)], ...counted]} />
            </Card>
            <Card title="Users over time">
              <AreaChart series={seriesOf(d.byUser)} bucket={bucketOf(d.byUser)} format={fmtNumber} height={200} />
            </Card>
            <div className="grid cols-2">
              <Card title="Users" description="The calls of the API keys a person owns count for them.">
                <DataTable items={itemsOf(d.users)} columns={[['user', 'User'], ['tools', 'Tools', (r) => fmtInt(r.tools)], ...counted]} />
              </Card>
              <Card title="API keys">
                <DataTable items={itemsOf(d.keys)} columns={[['apikey', 'API key'], ['tools', 'Tools', (r) => fmtInt(r.tools)], ...counted]} />
              </Card>
            </div>
            {itemsOf(d.sessions).length > 0 && (
              <Card title="Conversations" description="The conversations the clients name (ChatGPT: openai/session) and their end users (anonymized openai/subject). Click one for its calls.">
                <DataTable
                  items={itemsOf(d.sessions)}
                  onRow={(r) => navigate(`/workspaces/${workspace.id}/audit?session=${encodeURIComponent(r.session)}`)}
                  columns={[
                    ['session', 'Conversation', (r) => <span className="mono small">{r.session}</span>],
                    ['client', 'Client'],
                    ['subject', 'End user', (r) => <span className="mono small">{r.subject || '—'}</span>],
                    ['tools', 'Tools', (r) => fmtInt(r.tools)],
                    ...counted,
                    ['last_call', 'Last call', (r) => fmtDate(r.last_call)],
                  ]}
                />
              </Card>
            )}
          </div>
        )}
      </QueryState>
    </div>
  );
}

export function UpstreamsPage() {
  const { workspace } = useWorkspace();
  const observe = useObserve('upstreams');
  const state = useQueries(workspace, observe, {
    table: ['cloudapim_mcp_upstreams_table', { params: { top_n: 100 } }],
    overTime: ['cloudapim_mcp_calls_over_time', { params: { side: 'client' } }],
    failing: ['cloudapim_mcp_failing_connectors', { params: { top_n: 10 } }],
    fetches: ['cloudapim_mcp_failing_resource_fetches', { params: { top_n: 10 } }],
  });
  const d = state.data;
  return (
    <div className="content wide">
      <Header tab="upstreams" description="The MCP servers and APIs behind the servers: how they answer." observe={observe} state={state} />
      <QueryState state={state}>
        {d && (
          <div className="stack">
            <Card title="Upstreams">
              <DataTable
                items={itemsOf(d.table)}
                empty="No upstream call in this period: the servers only serve their own functions, or nobody called them"
                columns={[
                  ['upstream', 'Upstream'],
                  ['calls', 'Calls', (r) => fmtInt(r.calls)],
                  ['tool_calls', 'Tool calls', (r) => fmtInt(r.tool_calls)],
                  ['failures', 'Failures', (r) => fmtInt(r.failures)],
                  ['failure_rate_pct', 'Failure rate', (r) => `${r.failure_rate_pct}%`],
                  ['avg_ms', 'Avg', (r) => fmtMs(r.avg_ms)],
                  ['p95_ms', 'p95', (r) => fmtMs(r.p95_ms)],
                ]}
              />
            </Card>
            <Card title="Upstream calls over time">
              <StackedBars series={seriesOf(d.overTime)} bucket={bucketOf(d.overTime)} format={fmtNumber} height={200} />
            </Card>
            <div className="grid cols-2">
              <Card title="Failing upstreams">
                <HBars items={barsOf(d.failing)} empty="No failure in this period" />
              </Card>
              <Card title="Failing resource fetches">
                <HBars items={barsOf(d.fetches)} empty="No failure in this period" />
              </Card>
            </div>
          </div>
        )}
      </QueryState>
    </div>
  );
}

export function GatewayPage() {
  const { workspace } = useWorkspace();
  const observe = useObserve('gateway');
  // the requests of one address, picked in the addresses or in the requests
  const [ip, setIp] = useState(null);
  const state = useQueries(
    workspace,
    observe,
    {
      total: ['requests_total', { compare: true }],
      errors: ['errors_total', { compare: true }],
      statusTs: ['requests_by_status_class_ts'],
      pct: ['duration_percentiles_ts'],
      overhead: ['overhead_avg_ts'],
      traffic: ['traffic_in_out_ts'],
      status: ['requests_by_status'],
      countries: ['requests_by_country', { params: { top_n: 10 } }],
    }
  );
  const d = state.data;
  return (
    <div className="content wide">
      <Header tab="gateway" description="The HTTP side of the servers, as the gateway sees it: statuses, latency, overhead, traffic, origins. Every server together, or one of them." observe={observe} state={state} />
      {(
        <QueryState state={state}>
          {d && (
            <div className="stack">
              <div className="grid cols-2 kpis">
                <Kpi label="HTTP requests" value={scalarOf(d.total)} previous={compareOf(d.total)} format={fmtNumber} points={[]} />
                <Kpi label="HTTP errors" value={scalarOf(d.errors)} previous={compareOf(d.errors)} format={fmtNumber} points={[]} inverse />
              </div>
              <Card title="Requests by status">
                <StackedBars series={seriesOf(d.statusTs)} bucket={bucketOf(d.statusTs)} format={fmtNumber} height={220} />
              </Card>
              <div className="grid cols-2">
                <Card title="Duration percentiles">
                  <AreaChart series={seriesOf(d.pct)} bucket={bucketOf(d.pct)} format={fmtMs} height={200} />
                </Card>
                <Card title="Gateway overhead">
                  <AreaChart series={seriesOf(d.overhead)} bucket={bucketOf(d.overhead)} format={fmtMs} height={200} />
                </Card>
                <Card title="Traffic">
                  <AreaChart series={seriesOf(d.traffic)} bucket={bucketOf(d.traffic)} format={fmtNumber} height={200} />
                </Card>
                <Card title="Statuses">
                  <Donut items={barsOf(d.status)} />
                </Card>
                <Card title="Countries">
                  <HBars items={barsOf(d.countries)} />
                </Card>
              </div>
            </div>
          )}
        </QueryState>
      )}
      <div className="stack" style={{ marginTop: 16 }}>
        <ClientAddresses observe={observe} onIp={setIp} />
        <GatewayRequests observe={observe} ip={ip} onIp={setIp} />
      </div>
    </div>
  );
}

export function SecurityPage() {
  const { workspace, info } = useWorkspace();
  const can = useCan();
  const observe = useObserve('security');
  const threatStudio = !!(info && info.integrations && info.integrations.threat_studio);
  const state = useAsync(async () => {
    const q = (id, opts = {}) => mcpQuery(workspace.id, id, { period: observe.period, server: observe.server, ...opts }).catch((e) => ({ error: e.message }));
    const zeroTrust = observe.server
      ? await Promise.all([q('cloudapim_mcp_zero_trust_events_total'), q('cloudapim_mcp_zero_trust_blocked_total'), q('cloudapim_mcp_zero_trust_by_kind'), q('cloudapim_mcp_zero_trust_by_tool'), q('cloudapim_mcp_zero_trust_over_time')])
      : null;
    const fabric = threatStudio
      ? await Promise.all([q('cloudapim_security_events_total'), q('cloudapim_security_enforced_total'), q('cloudapim_security_events_over_time'), q('cloudapim_security_by_category'), q('cloudapim_security_top_sources', { params: { top_n: 10 } }), q('cloudapim_waf_top_rules', { params: { top_n: 10 } })])
      : null;
    return { zeroTrust, fabric };
  }, [workspace.id, observe.period, observe.server, threatStudio]);
  const d = state.data;
  const z = d && d.zeroTrust;
  const f = d && d.fabric;
  return (
    <div className="content wide">
      <Header tab="security" description="What the gateway caught: rug pulls, poisoned descriptions and results, secrets redacted, and the attacks the Threat Studio stopped." observe={observe} state={state} />
      {observe.apikey && <div className="faint small">The security events are not narrowed to the API key: most come before the gateway knows the caller.</div>}
      {threatStudio && (
        <div className="row end">
          <ThreatStudioLink workspace={workspace} canWrite={can('config:write')} />
        </div>
      )}
      <QueryState state={state}>
        {d && (
          <div className="stack">
            {f && (
              <>
                <div className="grid cols-2 kpis">
                  <Kpi label="Threat decisions" value={scalarOf(f[0])} format={fmtNumber} points={[]} inverse />
                  <Kpi label="Enforced" value={scalarOf(f[1])} format={fmtNumber} points={[]} inverse />
                </div>
                <Card title="Threat decisions over time">
                  <StackedBars series={seriesOf(f[2])} bucket={bucketOf(f[2])} format={fmtNumber} height={200} />
                </Card>
                <div className="grid cols-3">
                  <Card title="By detector">
                    <Donut items={barsOf(f[3])} />
                  </Card>
                  <Card title="Top sources">
                    <HBars items={barsOf(f[4])} />
                  </Card>
                  <Card title="Top WAF rules">
                    <HBars items={barsOf(f[5])} empty="No WAF rule matched" />
                  </Card>
                </div>
                <SecurityDecisions observe={observe} />
                <WafTrail observe={observe} />
              </>
            )}
            {!threatStudio && (
              <div className="card">
                <Empty title="No Threat Studio">Install the WAF extension of Cloud APIM to put a WAF, bot detection and IP reputation in front of the servers, and see their attacks here.</Empty>
              </div>
            )}
            {z ? (
              <>
                <div className="grid cols-2 kpis">
                  <Kpi label="Zero-trust alerts" value={scalarOf(z[0])} format={fmtNumber} points={[]} inverse />
                  <Kpi label="Blocked" value={scalarOf(z[1])} format={fmtNumber} points={[]} inverse />
                </div>
                <Card title="Zero-trust over time">
                  <StackedBars series={seriesOf(z[4])} bucket={bucketOf(z[4])} format={fmtNumber} height={200} />
                </Card>
                <div className="grid cols-2">
                  <Card title="By kind" description="Rug pulls, guardrails on descriptions and results, redactions.">
                    <Donut items={barsOf(z[2])} />
                  </Card>
                  <Card title="By tool">
                    <HBars items={barsOf(z[3])} />
                  </Card>
                </div>
              </>
            ) : (
              <div className="card">
                <Empty title="Zero-trust">Pick a server to see its zero-trust alerts.</Empty>
              </div>
            )}
          </div>
        )}
      </QueryState>
    </div>
  );
}
