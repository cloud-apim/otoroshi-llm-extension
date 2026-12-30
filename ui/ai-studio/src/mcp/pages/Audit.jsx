import { useEffect, useRef, useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Card, CopyButton, Empty, Field, Loading, PageHeader, Select, TextInput, useAsync } from '../../components/ui';
import { Icon } from '../../components/icons';
import { itemsOf, scalarOf } from '../../lib/analytics';
import { fmtDate, fmtInt, fmtMs, fmtRelative } from '../../lib/format';
import { backend } from '../../lib/backend';
import { checkPeriod } from '../lib/audit';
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

// the http request of a call, kept in its event when the server keeps it (`audit_http_request`)
const MASKED = '********';
function httpOf(call) {
  if (!call || !call.raw) return null;
  try {
    const raw = typeof call.raw === 'string' ? JSON.parse(call.raw) : call.raw;
    return (raw && raw.http) || null;
  } catch (e) {
    return null;
  }
}
const queryOf = (query) => {
  const parts = Object.entries(query || {}).flatMap(([k, vs]) => (vs || []).map((v) => `${encodeURIComponent(k)}=${v === MASKED ? MASKED : encodeURIComponent(v)}`));
  return parts.length ? `?${parts.join('&')}` : '';
};

function HttpRequest({ http, row }) {
  if (!http) {
    const studio = (row.client_name || '').startsWith('mcp-studio');
    return (
      <div className="faint small">
        {studio
          ? 'Called from the studio (the chat or the playground), in process: there was no HTTP request.'
          : 'Not kept for this server: turn on « Keep the HTTP request » in its settings to see the next ones.'}
      </div>
    );
  }
  const url = `${http.scheme}://${http.host}${http.path}${queryOf(http.query)}`;
  return (
    <div className="stack tight">
      <div className="row" style={{ gap: 8, minWidth: 0 }}>
        <Badge>{http.method}</Badge>
        <span className="mono small truncate" title={url}>
          {url}
        </span>
        <CopyButton text={url} />
        {http.protocol && <span className="faint small nowrap">{http.protocol}</span>}
      </div>
      <table className="table compact http-headers">
        <tbody>
          {(http.headers || []).map((h, i) => (
            <tr key={`${h.name}-${i}`}>
              <td className="mono small nowrap">{h.name}</td>
              <td className={`mono small ${h.value === MASKED ? 'faint' : ''}`}>{h.value === MASKED ? 'masked' : h.value}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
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
  const served = detail.data ? detail.data.calls.find((c) => c.id === row.id) || detail.data.calls.find((c) => c.side === 'server') : null;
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
      <Card title="HTTP request" description="As it reached the gateway. The values holding a credential are masked." className="span-2">
        <HttpRequest http={httpOf(served)} row={row} />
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

const TRAILS = { calls: { one: 'call', many: 'calls', label: 'Calls' }, payloads: { one: 'payload', many: 'payloads', label: 'Payloads' } };
const plural = (n, one, many) => `${fmtInt(n)} ${n === 1 ? one : many}`;
const hostOf = (url) => {
  try {
    return new URL(url).host;
  } catch (e) {
    return url;
  }
};

const PQ = ['ML-DSA-87', 'SLH-DSA-SHA2-256s'];

// a trail: sealed up to when, signed up to when (and with what), and what waits for its seal and its signature
function TrailLine({ trail }) {
  const t = TRAILS[trail.trail] || { one: 'row', many: 'rows', label: trail.trail };
  if (!trail.last) {
    return (
      <span className="small">
        <strong>{t.label}</strong>: {trail.enabled === false ? 'not sealed (danger zone: « Seal the payloads too »)' : 'the first seal comes with the next ones'}
      </span>
    );
  }
  return (
    <span className="small">
      <strong>{t.label}</strong> sealed up to <strong title={fmtDate(trail.sealed_until)}>{fmtRelative(trail.sealed_until)}</strong> · {plural(trail.last.seq, 'seal', 'seals')}
      {trail.signed_until ? (
        <>
          {' · signed up to '}
          <strong title={`${fmtDate(trail.signed_until)} · ${(trail.algorithms || []).join(' + ')}`}>{fmtRelative(trail.signed_until)}</strong>
          {` (${(trail.algorithms || []).join(' + ')})`}
        </>
      ) : (
        ' · not signed yet'
      )}
      {trail.unsigned_seals > 0 ? ` · ${plural(trail.unsigned_seals, 'seal waits', 'seals wait')} for the next signature` : ''}
      {trail.unsealed > 0 ? ` · ${plural(trail.unsealed, `newer ${t.one}`, `newer ${t.many}`)} waiting for their seal` : ''}
    </span>
  );
}

// the anchors: up to when the seals are out of reach of the gateway, by whom, and what waits
function AnchorsLine({ anchoring }) {
  if (!anchoring || !anchoring.enabled) return null;
  const until = anchoring.anchored_until && anchoring.anchored_until.calls;
  const authorities = [...(anchoring.authorities || []).map(hostOf), ...(anchoring.internal_authority ? ['the gateway itself (post-quantum)'] : [])];
  const by = [authorities.length > 0 && `stamped by ${authorities.join(' and ')}`, anchoring.copies && `copied to ${anchoring.copies}${anchoring.object_lock ? ` (${anchoring.object_lock.toLowerCase()} lock)` : ''}`].filter(Boolean);
  const last = anchoring.last;
  return (
    <div className="stack tight">
      <span className="small">
        {until ? (
          <>
            Anchored up to <strong title={fmtDate(until)}>{fmtRelative(until)}</strong>
          </>
        ) : (
          'Anchoring on: the first anchor comes with the next seals'
        )}
        {by.length > 0 ? ` · ${by.join(', ')}` : ' · signed and chained only: no timestamp authority, no bucket'}
        {` · every ${anchoring.every_minutes} min`}
      </span>
      {anchoring.internal_authority && (
        <span className="small warning-text">
          The gateway stamps its own anchors: not a third party, whoever holds the gateway holds its authority too.{' '}
          {anchoring.copies ? 'The copies of the bucket stay out of its reach.' : 'Add a bucket, or an authority of another Otoroshi, to keep them out of its reach.'}
        </span>
      )}
      {anchoring.waiting_stamp > 0 && (
        <span className="small warning-text">
          {plural(anchoring.waiting_stamp, 'anchor waits', 'anchors wait')} for a timestamp{last && last.tsa_error ? `: ${last.tsa_error}` : ''}
        </span>
      )}
      {anchoring.waiting_copy > 0 && (
        <span className="small warning-text">
          {plural(anchoring.waiting_copy, 'anchor waits', 'anchors wait')} for a copy{last && last.copy_error ? `: ${last.copy_error}` : ''}
        </span>
      )}
    </div>
  );
}

function download(json, name) {
  const blob = new Blob([JSON.stringify(json, null, 2)], { type: 'application/json' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = name;
  a.click();
  URL.revokeObjectURL(url);
}

/**
 * Whether the audit trail is sealed (the calls, the payloads) and anchored, and the period checked again on demand:
 * the signature and the chain of the seals, their rows read again, and the anchors that hold them (their timestamp,
 * their copy in the bucket).
 */
function IntegrityStrip({ workspace, period }) {
  const status = useAsync(() => backend.run('audit.seals', workspace.id).catch((e) => ({ error: e })), [workspace.id]);
  const [report, setReport] = useState(null);
  const [checking, setChecking] = useState(false);
  const [exporting, setExporting] = useState(false);
  const can = useCan();
  // the period being checked: a check stops when another period is picked, or the page left
  const current = useRef(period);
  useEffect(() => {
    current.current = period;
    setReport(null);
    return () => {
      current.current = null;
    };
  }, [period]);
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
  const trails = (s.trails || []).filter((t) => t.trail === 'calls' || t.last || t.enabled || t.unsealed > 0);
  const verify = () => {
    const bounds = boundsOf(period);
    setChecking(true);
    setReport(null);
    checkPeriod(
      (after) => backend.run('audit.verify', workspace.id, { body: { ...bounds, after } }),
      (r) => {
        if (current.current !== period) return false;
        setReport(r);
        return true;
      }
    )
      .catch((e) => current.current === period && setReport({ error: e.message }))
      .finally(() => setChecking(false));
  };
  // the rows of the proof are the calls of the whole organization
  const withRows = can('audit:rows');
  const proof = () => {
    const { from, to } = boundsOf(period);
    setExporting(true);
    backend
      .run('audit.proof', workspace.id, { query: { from, to, rows: withRows ? 'true' : 'false' } })
      .then((json) => download(json, `audit-proof-${workspace.id}-${new Date(from).toISOString().slice(0, 10)}.json`))
      .catch((e) => setReport({ error: e.message }))
      .finally(() => setExporting(false));
  };
  const ok = report && !report.error;
  const brokenSeals = ok ? report.trails.flatMap((t) => t.seals.filter((x) => !x.ok).map((x) => ({ ...x, trail: t.trail }))) : [];
  const brokenAnchors = ok && report.anchors ? report.anchors.anchors.filter((x) => !x.ok) : [];
  const sealWarnings = ok ? report.trails.flatMap((t) => t.seals.flatMap((x) => x.warnings.filter((w) => w !== 'not signed yet'))) : [];
  const unsignedInPeriod = ok ? report.trails.reduce((n, t) => n + (t.waiting_signature || 0), 0) : 0;
  const warnings = [
    ...new Set([...sealWarnings, ...(ok && report.anchors ? report.anchors.anchors.flatMap((x) => x.warnings) : [])]),
    ...(unsignedInPeriod > 0 ? [`${plural(unsignedInPeriod, 'seal of the period waits', 'seals of the period wait')} for the next signature`] : []),
  ];
  const broken = ok ? report.trails.reduce((n, t) => n + t.altered, 0) + (report.anchors ? report.anchors.altered + report.anchors.issues.length : 0) : 0;
  const left = ok ? report.trails.reduce((n, t) => n + (t.left || 0), 0) + ((report.anchors && report.anchors.left) || 0) : 0;
  const anchored = ok && report.anchors ? report.anchors : null;
  return (
    <div className={`integrity stack tight ${ok ? (report.intact ? 'ok' : broken > 0 ? 'ko' : '') : ''}`}>
      <div className="row between" style={{ alignItems: 'flex-start' }}>
        <div className="row" style={{ gap: 8, alignItems: 'flex-start' }}>
          <Icon name="lock" />
          <div className="stack tight">
            {trails.map((t) => (
              <TrailLine key={t.trail} trail={t} />
            ))}
            <AnchorsLine anchoring={s.anchoring} />
          </div>
          {s.post_quantum && (
            <Badge kind="info" title="The seals and the anchors are signed with ML-DSA-87 and SLH-DSA-SHA2-256s together">
              Post-quantum
            </Badge>
          )}
          {ok && report.intact && <Badge kind="positive">Intact</Badge>}
          {ok && broken > 0 && <Badge kind="negative">{`${broken} broken`}</Badge>}
          {ok && !report.complete && <Badge kind="warning">{checking ? `Checking, ${fmtInt(left)} left` : `Not checked to its end, ${fmtInt(left)} left`}</Badge>}
        </div>
        <div className="row" style={{ gap: 6 }}>
          <button className="btn sm" disabled={exporting || !s.last} onClick={proof} title={withRows ? 'The seals, their rows and the anchors of the period, with the public keys: what an auditor checks away from the gateway' : 'The seals and the anchors of the period, with the public keys. The rows are the calls of the whole organization: who can read all of it gets them too'}>
            <Icon name="download" />
            {exporting ? 'Exporting…' : 'Proof'}
          </button>
          <button className="btn sm" disabled={checking || !s.last} onClick={verify} title="Check the chains of the seals of the period and the signatures that hold them, read their rows again, and check the anchors that hold them">
            <Icon name="check" />
            {checking ? 'Checking…' : 'Verify the period'}
          </button>
        </div>
      </div>
      {report && report.error && <div className="alert error small">{report.error}</div>}
      {ok && (
        <span className="faint small">
          {report.trails
            .map((t) => {
              const n = TRAILS[t.trail] || { one: 'row', many: 'rows', label: t.trail };
              return t.checked === 0 ? `${n.label}: no seal in this period` : `${n.label}: ${plural(t.checked, 'seal', 'seals')}, ${plural(t.rows, n.one, n.many)} read again`;
            })
            .join(' · ')}
          {anchored && anchored.checked > 0
            ? ` · Anchors: ${fmtInt(anchored.checked)} checked${anchored.stamped ? ', with their timestamps' : ''}${anchored.copies ? `, against their copies in ${anchored.copies}` : ''}`
            : ''}
        </span>
      )}
      {brokenSeals.map((x) => (
        <div key={`${x.trail}-${x.seq}`} className="small negative-text">
          {(TRAILS[x.trail] || { label: x.trail }).label} seal #{x.seq} ({fmtDate(x.from)} – {fmtDate(x.to)}): {x.issues.join('; ')}
        </div>
      ))}
      {brokenAnchors.map((x) => (
        <div key={`anchor-${x.seq}`} className="small negative-text">
          Anchor #{x.seq} ({fmtDate(x.anchored_at)}): {x.issues.join('; ')}
        </div>
      ))}
      {anchored &&
        anchored.issues.map((x) => (
          <div key={x} className="small negative-text">
            {x}
          </div>
        ))}
      {warnings.map((w) => (
        <div key={w} className="small warning-text">
          {w}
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
