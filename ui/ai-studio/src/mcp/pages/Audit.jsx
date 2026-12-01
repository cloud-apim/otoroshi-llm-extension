import { useEffect, useState } from 'react';
import { useWorkspace } from '../App';
import { Badge, Card, CopyButton, Empty, Field, Loading, PageHeader, Select, TextInput, useAsync } from '../../components/ui';
import { Icon } from '../../components/icons';
import { itemsOf, scalarOf } from '../../lib/analytics';
import { fmtDate, fmtInt, fmtMs, fmtRelative } from '../../lib/format';
import { backend } from '../../lib/backend';
import { JsonBlock } from '../components/toolresult';
import { barsOf, mcpQuery, ObserveBar, QueryState, useObserve } from '../components/observe';
import { useQueryState } from '../../lib/router';

// an identifier, copyable
function Id({ value }) {
  if (!value) return '—';
  return (
    <span className="row" style={{ gap: 4 }}>
      <span className="mono small truncate">{value}</span>
      <CopyButton text={value} />
    </span>
  );
}

// how much the clients say of who and which conversation the calls are for (ChatGPT does)
function SubjectsStrip({ workspace, observe }) {
  const stats = useAsync(async () => {
    const q = (id, opts = {}) => mcpQuery(workspace.id, id, { period: observe.period, server: observe.server, ...opts });
    const [subjects, sessions, named, total, top] = await Promise.all([
      q('cloudapim_mcp_distinct_subjects'),
      q('cloudapim_mcp_distinct_sessions'),
      q('cloudapim_mcp_calls_with_subject'),
      q('cloudapim_mcp_calls_total'),
      q('cloudapim_mcp_top_subjects', { params: { top_n: 5 } }),
    ]);
    return { subjects: scalarOf(subjects), sessions: scalarOf(sessions), named: scalarOf(named), total: scalarOf(total), top: barsOf(top) };
  }, [workspace.id, observe.period, observe.server]);
  const d = stats.data;
  if (!d || (d.subjects === 0 && d.sessions === 0)) return null;
  return (
    <div className="card row" style={{ gap: 28, flexWrap: 'wrap' }}>
      <div>
        <div className="label-small">End users</div>
        <div className="uptime-value">{d.subjects}</div>
      </div>
      <div>
        <div className="label-small">Conversations</div>
        <div className="uptime-value">{d.sessions}</div>
      </div>
      <div>
        <div className="label-small">Calls naming their user</div>
        <div className="uptime-value">{d.total > 0 ? `${Math.round((d.named / d.total) * 100)}%` : '—'}</div>
      </div>
      {d.top.length > 0 && (
        <div className="grow">
          <div className="label-small">Most active end users</div>
          <div className="row" style={{ gap: 6, flexWrap: 'wrap', marginTop: 6 }}>
            {d.top.map((t) => (
              <Badge key={t.key}>
                <span className="mono">{t.label}</span> · {t.value}
              </Badge>
            ))}
          </div>
        </div>
      )}
    </div>
  );
}

function statusOf(r) {
  if (r.tool_error) return <Badge kind="warning">tool error</Badge>;
  if (r.err) return <Badge kind="negative">error</Badge>;
  return <Badge kind="positive">ok</Badge>;
}

// everything audited for one request: the call, the upstream calls made for it, its payload when the server keeps it
function CallDetail({ workspace, row, server }) {
  const detail = useAsync(async () => {
    const [calls, payload] = await Promise.all([
      mcpQuery(workspace.id, 'cloudapim_mcp_call_detail', { period: '90d', server, params: { request_id: row.request_id } }),
      mcpQuery(workspace.id, 'cloudapim_mcp_call_payload', { period: '90d', server, params: { request_id: row.request_id } }),
    ]);
    return { calls: itemsOf(calls), payload: itemsOf(payload)[0] };
  }, [workspace.id, row.request_id]);
  if (detail.loading) return <Loading />;
  if (detail.error) return <div className="alert error">{detail.error.message}</div>;
  const d = detail.data;
  const payload = d.payload && d.payload.raw;
  return (
    <div className="audit-detail grid cols-2">
      <Card title="Call">
        <dl className="facts">
          <dt>Request</dt>
          <dd>
            <Id value={row.request_id} />
          </dd>
          {row.client_request_id && row.client_request_id !== row.request_id && (
            <>
              <dt>Client request</dt>
              <dd>
                <Id value={row.client_request_id} />
              </dd>
            </>
          )}
          <dt>Conversation</dt>
          <dd>
            <Id value={row.client_session} />
          </dd>
          <dt>End user</dt>
          <dd>
            <Id value={row.client_subject} />
          </dd>
          <dt>IP</dt>
          <dd className="mono small">{row.client_ip || '—'}</dd>
          <dt>Server</dt>
          <dd>{row.route_name || row.route_id}</dd>
          <dt>Client</dt>
          <dd>{[row.client_name, row.client_version].filter(Boolean).join(' ') || '—'}</dd>
          <dt>User</dt>
          <dd>{row.user_email || row.apikey_owner || '—'}</dd>
          <dt>Subject</dt>
          <dd className="mono">{row.subject || '—'}</dd>
          <dt>OAuth client</dt>
          <dd className="mono">{row.oauth_client_id || '—'}</dd>
          <dt>API key</dt>
          <dd>{row.apikey_name || row.apikey_id || '—'}</dd>
          <dt>User agent</dt>
          <dd className="small">{row.user_agent || '—'}</dd>
          <dt>Protocol</dt>
          <dd>{[row.transport, row.protocol_version].filter(Boolean).join(' · ') || '—'}</dd>
        </dl>
        {row.error_message && <div className="alert error">{row.error_message}</div>}
      </Card>
      <Card title="Upstream calls" description="What the gateway called for this request.">
        {d.calls.filter((c) => c.side !== 'server').length === 0 ? (
          <div className="faint small">None: served by the functions of the server, or nothing to call.</div>
        ) : (
          <table className="table compact">
            <tbody>
              {d.calls
                .filter((c) => c.side !== 'server')
                .map((c) => (
                  <tr key={c.id}>
                    <td>{c.connector_name || c.target || c.side}</td>
                    <td className="mono small">{c.method}</td>
                    <td>{statusOf(c)}</td>
                    <td className="faint small">{fmtMs(c.duration_ms)}</td>
                  </tr>
                ))}
            </tbody>
          </table>
        )}
      </Card>
      {payload ? (
        <>
          <Card title="Arguments">
            <JsonBlock value={payload.arguments} />
          </Card>
          <Card title="Result">
            <JsonBlock value={payload.result || payload.rpc_error} />
          </Card>
        </>
      ) : (
        <Card title="Arguments and result">
          <div className="faint small">Not kept for this server: turn on the capture of payloads in its settings to keep them in the audit trail.</div>
        </Card>
      )}
    </div>
  );
}

const UNITS = { h: 3600000, d: 86400000 };
// the bounds of a period of the studio, in epoch millis
function boundsOf(period) {
  const range = /^(\d+)_(\d+)$/.exec(period || '');
  if (range) return { from: Number(range[1]), to: Number(range[2]) };
  const m = /^(\d+)([hd])$/.exec(period || '24h') || [null, '24', 'h'];
  return { from: Date.now() - Number(m[1]) * UNITS[m[2]], to: Date.now() };
}

/**
 * Whether the audit trail is sealed, and the seals of the period checked again on demand: their signature, their
 * chain, and their calls read again (a call changed, removed or added after its seal shows).
 */
function IntegrityStrip({ workspace, period }) {
  const status = useAsync(() => backend.run('audit.seals', workspace.id).catch((e) => ({ error: e })), [workspace.id]);
  const [report, setReport] = useState(null);
  const [checking, setChecking] = useState(false);
  useEffect(() => setReport(null), [period]);
  const s = status.data;
  if (!s || s.error) return null;
  if (!s.enabled && !s.last) {
    return (
      <div className="integrity row faint small">
        <Icon name="lock" />
        The audit trail is not sealed: turn on « Seal the audit trail » in the danger zone of Otoroshi (MCP Studio).
      </div>
    );
  }
  const verify = () => {
    setChecking(true);
    backend
      .run('audit.verify', workspace.id, { body: boundsOf(period) })
      .then(setReport)
      .catch((e) => setReport({ error: e.message }))
      .finally(() => setChecking(false));
  };
  const altered = report && !report.error ? report.seals.filter((x) => !x.ok) : [];
  return (
    <div className={`integrity stack tight ${report && !report.error ? (report.intact ? 'ok' : 'ko') : ''}`}>
      <div className="row between">
        <div className="row" style={{ gap: 8 }}>
          <Icon name="lock" />
          {s.last ? (
            <span className="small">
              Sealed up to <strong title={fmtDate(s.sealed_until)}>{fmtRelative(s.sealed_until)}</strong> · {fmtInt(s.last.seq)} seal{s.last.seq === 1 ? '' : 's'}
              {s.unsealed > 0 ? ` · ${fmtInt(s.unsealed)} newer calls waiting for their seal` : ''}
            </span>
          ) : (
            <span className="small">Sealing on: the first seal comes with the next calls.</span>
          )}
          {report && !report.error && (report.intact ? <Badge kind="positive">Intact</Badge> : <Badge kind="negative">{`${report.altered} seal${report.altered === 1 ? '' : 's'} broken`}</Badge>)}
        </div>
        <button className="btn sm" disabled={checking || !s.last} onClick={verify} title="Check the signatures and the chain of the seals of the period, and read their calls again">
          <Icon name="check" />
          {checking ? 'Checking…' : 'Verify the period'}
        </button>
      </div>
      {report && report.error && <div className="alert error small">{report.error}</div>}
      {report && !report.error && (
        <span className="faint small">
          {report.checked === 0
            ? 'No seal in this period.'
            : `${fmtInt(report.checked)} seal${report.checked === 1 ? '' : 's'}, ${fmtInt(report.calls)} call${report.calls === 1 ? '' : 's'} checked: signatures, chain, and the calls read again.`}
        </span>
      )}
      {altered.map((x) => (
        <div key={x.seq} className="small negative-text">
          Seal #{x.seq} ({fmtDate(x.from)} – {fmtDate(x.to)}): {x.issues.join('; ')}
        </div>
      ))}
    </div>
  );
}

export function AuditPage() {
  const { workspace } = useWorkspace();
  const observe = useObserve('audit', '24h');
  const [query] = useQueryState();
  const [filters, setFilters] = useState({ tool: '', status: '', client: '', session: query.session || '', search: '', request_id: query.request || '' });
  const [pages, setPages] = useState([]);
  const [open, setOpen] = useState(null);
  const params = Object.fromEntries(Object.entries(filters).filter(([, v]) => v));
  const first = useAsync(
    () => mcpQuery(workspace.id, 'cloudapim_mcp_calls_log', { period: observe.period, server: observe.server, params: { ...params, side: 'server', limit: 50 } }),
    [workspace.id, observe.period, observe.server, JSON.stringify(filters)]
  );
  useEffect(() => setPages([]), [first.data]);
  // a link to one request opens it
  useEffect(() => {
    const rows0 = itemsOf(first.data);
    if (filters.request_id && rows0.length > 0 && open === null) setOpen(rows0[0].id);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [first.data]);
  const rows = [...itemsOf(first.data), ...pages.flatMap((p) => itemsOf(p))];
  const next = (pages.length ? pages[pages.length - 1] : first.data || {}).data;
  const more = () =>
    mcpQuery(workspace.id, 'cloudapim_mcp_calls_log', { period: observe.period, server: observe.server, params: { ...params, side: 'server', limit: 50, before: next.next_before } }).then((p) => setPages([...pages, p]));
  const set = (patch) => setFilters({ ...filters, ...patch });
  return (
    <div className="content wide">
      <PageHeader title="Audit trail" description="Every call of the servers, one by one: who, with which client, what it did, and how it went.">
        <ObserveBar workspace={workspace} observe={observe} loading={first.loading} loadedAt={first.loadedAt} onRefresh={first.reload} />
      </PageHeader>
      <IntegrityStrip workspace={workspace} period={observe.period} />
      <SubjectsStrip workspace={workspace} observe={observe} />
      <div className="card row" style={{ gap: 12, flexWrap: 'wrap', alignItems: 'flex-end' }}>
        <Field label="Tool">
          <TextInput value={filters.tool} onChange={(tool) => set({ tool })} placeholder="any" />
        </Field>
        <Field label="Client">
          <TextInput value={filters.client} onChange={(client) => set({ client })} placeholder="Claude, Cursor…" />
        </Field>
        <Field label="Status">
          <Select
            value={filters.status}
            onChange={(status) => set({ status })}
            options={[
              { value: '', label: 'Any' },
              { value: 'ok', label: 'Succeeded' },
              { value: 'error', label: 'Protocol error' },
              { value: 'tool_error', label: 'Tool error' },
            ]}
          />
        </Field>
        <Field label="Conversation">
          <TextInput value={filters.session} onChange={(session) => set({ session })} placeholder="a session id" />
        </Field>
        <Field label="Request">
          <TextInput value={filters.request_id} onChange={(request_id) => set({ request_id })} placeholder="a request id" />
        </Field>
        <Field label="Search" className="grow">
          <TextInput value={filters.search} onChange={(search) => set({ search })} placeholder="a user, a key, an IP, an error…" />
        </Field>
      </div>
      <QueryState state={first} empty={first.data && rows.length === 0 ? <Empty title="No call">Nothing matches in this period.</Empty> : null}>
        <div className="card">
          <table className="table audit">
            <thead>
              <tr>
                <th>Time</th>
                <th>Server</th>
                <th>Method</th>
                <th>Tool</th>
                <th>Client</th>
                <th>Who</th>
                <th>End user</th>
                <th>IP</th>
                <th>Status</th>
                <th>Duration</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((r) => [
                <tr key={r.id} className="clickable" onClick={() => setOpen(open === r.id ? null : r.id)}>
                  <td className="small">{fmtDate(r.ts)}</td>
                  <td className="small">{r.route_name || r.route_id}</td>
                  <td className="mono small">{r.method}</td>
                  <td className="mono small">{r.tool || r.target || ''}</td>
                  <td className="small">{r.client_name || '—'}</td>
                  <td className="small">{r.user_email || r.apikey_owner || r.apikey_name || '—'}</td>
                  <td className="mono small truncate" style={{ maxWidth: 140 }} title={r.client_session ? `conversation ${r.client_session}` : ''}>
                    {r.client_subject || '—'}
                  </td>
                  <td className="mono small">{r.client_ip || '—'}</td>
                  <td>{statusOf(r)}</td>
                  <td className="small">{fmtMs(r.duration_ms)}</td>
                </tr>,
                open === r.id && (
                  <tr key={`${r.id}-detail`} className="detail">
                    <td colSpan={10}>
                      <CallDetail workspace={workspace} row={r} server={observe.server} />
                    </td>
                  </tr>
                ),
              ])}
            </tbody>
          </table>
          {next && next.next_before && (
            <div className="row" style={{ marginTop: 12 }}>
              <button className="btn" onClick={more}>
                <Icon name="chevron" />
                Older calls
              </button>
            </div>
          )}
        </div>
      </QueryState>
    </div>
  );
}
