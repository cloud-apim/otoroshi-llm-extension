import { useEffect, useMemo, useState } from 'react';
import { useWorkspace } from '../App';
import { Badge, Card, Drawer, Loading, Select, TextInput, useAsync } from '../../components/ui';
import { fmtDate, fmtInt, fmtMs, fmtRelative } from '../../lib/format';
import { itemsOf } from '../../lib/analytics';
import { mcpQuery } from './observe';
import { JsonBlock } from './toolresult';
import { threatStudio } from './threatstudio';

// a country code as its flag
export function flagOf(code) {
  if (!code || !/^[A-Za-z]{2}$/.test(code)) return '';
  return String.fromCodePoint(...code.toUpperCase().split('').map((c) => 0x1f1e6 + c.charCodeAt(0) - 65));
}

/**
 * Where addresses are, from the databases of the Threat Studio (its workspace for this one must exist): country,
 * city, network. Null when the Threat Studio is absent, or does not cover the workspace.
 */
export function useGeo(ips) {
  const { workspace, info } = useWorkspace();
  const enabled = !!(info && info.integrations && info.integrations.threat_studio);
  const key = useMemo(() => [...new Set((ips || []).filter(Boolean))].sort().join(','), [ips]);
  const [geo, setGeo] = useState(null);
  useEffect(() => {
    if (!enabled || !key) return;
    let live = true;
    threatStudio
      .geo(workspace, key.split(','))
      .then((r) => live && r && setGeo((g) => ({ results: { ...((g && g.results) || {}), ...(r.results || {}) }, attributions: r.attributions || (g && g.attributions) || [], sources: r.sources })))
      .catch(() => {});
    return () => {
      live = false;
    };
  }, [enabled, key, workspace.id]);
  return geo;
}

// an address, where it is and the network it belongs to
export function IpCell({ ip, geo, country }) {
  if (!ip) return <span className="faint">—</span>;
  const g = geo && geo.results && geo.results[ip];
  const code = (g && (g.country || g.countryCode)) || country;
  const place = g && [g.city, g.countryName || g.country_name].filter(Boolean).join(', ');
  const network = g && (g.org || g.organization || g.asOrganization || g.as_org || (g.asn ? `AS${g.asn}` : null));
  return (
    <span className="ip-cell" title={[place, network].filter(Boolean).join(' · ') || ip}>
      {code && <span className="flag">{flagOf(code)}</span>}
      <span className="mono small">{ip}</span>
      {(place || network) && <span className="faint small truncate">{[place, network].filter(Boolean).join(' · ')}</span>}
    </span>
  );
}

// the free databases are licensed on the condition that whoever shows them says where from
export function GeoAttributions({ geo }) {
  const list = (geo && geo.attributions) || [];
  if (list.length === 0) return null;
  return (
    <div className="faint small">
      Locations:{' '}
      {list.map((a, i) => (
        <span key={i}>
          {i > 0 ? ', ' : ''}
          {a.url ? (
            <a href={a.url} target="_blank" rel="noreferrer">
              {a.text}
            </a>
          ) : (
            a.text
          )}
        </span>
      ))}
    </div>
  );
}

const statusKind = (s) => (s >= 500 ? 'negative' : s >= 400 ? 'warning' : s >= 300 ? 'info' : 'positive');

// a log read a page at a time, newest first, from a query that pages with `before` / `before_id`
function usePagedLog(query, observe, params, deps) {
  const { workspace } = useWorkspace();
  const [pages, setPages] = useState([]);
  const first = useAsync(() => mcpQuery(workspace.id, query, { period: observe.period, server: observe.server, params, filters: observe.filters }), [workspace.id, observe.period, observe.server, observe.apikey, ...deps]);
  useEffect(() => setPages([]), [first.data]);
  const all = [first.data, ...pages].filter(Boolean);
  const last = all.length ? all[all.length - 1].data || {} : {};
  const rows = all.flatMap((p) => itemsOf(p));
  const more = last.next_before
    ? () =>
        mcpQuery(workspace.id, query, { period: observe.period, server: observe.server, filters: observe.filters, params: { ...params, before: last.next_before, before_id: last.next_before_id || undefined } }).then((p) =>
          setPages((ps) => [...ps, p])
        )
    : null;
  return { first, rows, more };
}

function RawDrawer({ title, query, id, onClose, observe }) {
  const { workspace } = useWorkspace();
  const detail = useAsync(() => (id ? mcpQuery(workspace.id, query, { period: observe.period, server: observe.server, params: { id } }) : Promise.resolve(null)), [id]);
  const item = itemsOf(detail.data)[0];
  return (
    <Drawer title={title} open={!!id} onClose={onClose}>
      {detail.loading && <Loading />}
      {!detail.loading && !item && <div className="faint">Not found in this period.</div>}
      {item && (
        <div className="stack tight">
          <span className="faint small">{fmtDate(item.ts)}</span>
          <JsonBlock value={item.raw} maxHeight={640} />
        </div>
      )}
    </Drawer>
  );
}

/**
 * The requests the gateway served on the routes of the servers, one by one, as it recorded them: what the raw
 * events of a WAF console show.
 */
export function GatewayRequests({ observe, ip, onIp }) {
  const [status, setStatus] = useState('');
  const [search, setSearch] = useState('');
  const [query, setQuery] = useState('');
  const [open, setOpen] = useState(null);
  useEffect(() => {
    const t = setTimeout(() => setQuery(search), 400);
    return () => clearTimeout(t);
  }, [search]);
  const params = Object.fromEntries(Object.entries({ status, search: query, ip, limit: 50 }).filter(([, v]) => v));
  const { first, rows, more } = usePagedLog('cloudapim_mcp_gateway_requests_log', observe, params, [status, query, ip]);
  const geo = useGeo(rows.map((r) => r.from_ip));
  // the agent is only known with a user agent plugin on the routes
  const agents = rows.some((r) => r.user_agent);
  return (
    <Card
      title="Requests"
      description="Every request of the servers as the gateway recorded it, newest first. A row opens the event as it was stored."
      actions={
        <div className="row" style={{ gap: 6 }}>
          {ip && (
            <button className="btn sm" onClick={() => onIp(null)} title="Every address">
              {ip} ✕
            </button>
          )}
          <Select
            className="sm"
            value={status}
            onChange={setStatus}
            options={[
              { value: '', label: 'Every status' },
              { value: 'errors', label: 'Errors' },
              { value: '2xx', label: '2xx' },
              { value: '3xx', label: '3xx' },
              { value: '4xx', label: '4xx' },
              { value: '5xx', label: '5xx' },
            ]}
          />
          <TextInput className="sm" value={search} onChange={setSearch} placeholder="path, host, agent, key…" />
        </div>
      }
    >
      {first.loading && !first.data && <Loading />}
      {first.error && <div className="faint small">{first.error.message}</div>}
      {first.data && rows.length === 0 && <div className="faint small">No request in this period.</div>}
      {rows.length > 0 && (
        <div className="stack tight">
          <table className="table compact events">
            <thead>
              <tr>
                <th>Time</th>
                <th>Server</th>
                <th>Request</th>
                <th>Status</th>
                <th>Duration</th>
                <th>Client</th>
                {agents && <th>Agent</th>}
              </tr>
            </thead>
            <tbody>
              {rows.map((r) => (
                <tr key={r.id} className="clickable" onClick={() => setOpen(r.id)}>
                  <td className="nowrap small" title={fmtDate(r.ts)}>
                    {fmtDate(r.ts)}
                  </td>
                  <td className="small truncate" style={{ maxWidth: 200 }}>
                    {(r.route_name || '').replace(/^MCP Studio - [^-]+ - /, '')}
                  </td>
                  <td className="mono small truncate" style={{ maxWidth: 220 }}>
                    {r.method} {r.path || ''}
                  </td>
                  <td>
                    <Badge kind={statusKind(r.status)}>{r.status}</Badge>
                  </td>
                  <td className="small nowrap" title={`overhead ${fmtMs(r.overhead_ms)}`}>
                    {fmtMs(r.duration_ms)}
                  </td>
                  <td
                    onClick={(e) => {
                      e.stopPropagation();
                      onIp(r.from_ip);
                    }}
                    title="Only this address"
                  >
                    <IpCell ip={r.from_ip} geo={geo} country={r.country} />
                  </td>
                  {agents && (
                    <td className="faint small truncate" style={{ maxWidth: 200 }} title={r.user_agent}>
                      {r.user_agent}
                    </td>
                  )}
                </tr>
              ))}
            </tbody>
          </table>
          <div className="row between">
            <GeoAttributions geo={geo} />
            {more && (
              <button className="btn sm" onClick={more}>
                More
              </button>
            )}
          </div>
        </div>
      )}
      <RawDrawer title="Gateway event" query="cloudapim_mcp_gateway_request_detail" id={open} onClose={() => setOpen(null)} observe={observe} />
    </Card>
  );
}

/** the addresses that called the servers, where they are, and how they called */
export function ClientAddresses({ observe, onIp }) {
  const { workspace } = useWorkspace();
  const top = useAsync(() => mcpQuery(workspace.id, 'cloudapim_mcp_gateway_top_ips', { period: observe.period, server: observe.server, filters: observe.filters, params: { top_n: 20 } }), [workspace.id, observe.period, observe.server, observe.apikey]);
  const rows = itemsOf(top.data);
  const geo = useGeo(rows.map((r) => r.from_ip));
  const agents = rows.some((r) => r.user_agent);
  return (
    <Card title="Client addresses" description="Who called the servers, by request count. Assistants call from a few addresses of their own: an address with many errors is worth a look.">
      {top.loading && !top.data && <Loading />}
      {top.data && rows.length === 0 && <div className="faint small">No request in this period.</div>}
      {rows.length > 0 && (
        <div className="stack tight">
          <table className="table compact events">
            <thead>
              <tr>
                <th>Address</th>
                <th>Requests</th>
                <th>Errors</th>
                <th>Servers</th>
                <th>Last seen</th>
                {agents && <th>Agent</th>}
              </tr>
            </thead>
            <tbody>
              {rows.map((r) => (
                <tr key={r.from_ip} className="clickable" onClick={() => onIp(r.from_ip)} title="Its requests">
                  <td>
                    <IpCell ip={r.from_ip} geo={geo} country={r.country} />
                  </td>
                  <td className="small">{fmtInt(r.requests)}</td>
                  <td className="small">{r.errors > 0 ? <Badge kind="warning">{fmtInt(r.errors)}</Badge> : <span className="faint">0</span>}</td>
                  <td className="small">{fmtInt(r.servers)}</td>
                  <td className="small nowrap" title={fmtDate(r.last_seen)}>
                    {fmtRelative(r.last_seen)}
                  </td>
                  {agents && (
                    <td className="faint small truncate" style={{ maxWidth: 260 }} title={r.user_agent}>
                      {r.user_agent}
                    </td>
                  )}
                </tr>
              ))}
            </tbody>
          </table>
          <GeoAttributions geo={geo} />
        </div>
      )}
    </Card>
  );
}

/** what the Threat Studio decided on the requests of the servers, one decision at a time */
export function SecurityDecisions({ observe }) {
  const [enforced, setEnforced] = useState('');
  const [open, setOpen] = useState(null);
  const params = Object.fromEntries(Object.entries({ enforced: enforced === '' ? undefined : enforced === 'true', limit: 50 }).filter(([, v]) => v !== undefined));
  const { first, rows, more } = usePagedLog('cloudapim_security_decisions_log', observe, params, [enforced]);
  const geo = useGeo(rows.map((r) => r.from_ip));
  return (
    <Card
      title="Decisions"
      description="Each decision of the Threat Studio on the requests of the servers: what fired, what it did, against whom."
      actions={
        <Select
          className="sm"
          value={enforced}
          onChange={setEnforced}
          options={[
            { value: '', label: 'Every decision' },
            { value: 'true', label: 'Enforced' },
            { value: 'false', label: 'Observed only' },
          ]}
        />
      }
    >
      {first.loading && !first.data && <Loading />}
      {first.data && rows.length === 0 && <div className="faint small">No decision in this period.</div>}
      {rows.length > 0 && (
        <div className="stack tight">
          <table className="table compact events">
            <thead>
              <tr>
                <th>Time</th>
                <th>Server</th>
                <th>Detector</th>
                <th>Action</th>
                <th>Score</th>
                <th>Source</th>
                <th>Signals</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((r) => (
                <tr key={r.id} className="clickable" onClick={() => setOpen(r.id)}>
                  <td className="nowrap small">{fmtDate(r.ts)}</td>
                  <td className="small truncate" style={{ maxWidth: 180 }}>
                    {(r.route_name || '').replace(/^MCP Studio - [^-]+ - /, '')}
                  </td>
                  <td className="small">{r.category}</td>
                  <td>
                    <Badge kind={r.enforced ? 'negative' : ''}>{`${r.action}${r.enforced ? '' : ' (observed)'}`}</Badge>
                  </td>
                  <td className="small">{r.score ?? '—'}</td>
                  <td>
                    <IpCell ip={r.from_ip} geo={geo} />
                  </td>
                  <td className="faint small truncate" style={{ maxWidth: 220 }}>
                    {(r.tags || []).join(', ')}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          <div className="row between">
            <GeoAttributions geo={geo} />
            {more && (
              <button className="btn sm" onClick={more}>
                More
              </button>
            )}
          </div>
        </div>
      )}
      <RawDrawer title="Security decision" query="cloudapim_security_decision_detail" id={open} onClose={() => setOpen(null)} observe={observe} />
    </Card>
  );
}

/** the requests the rule engine of the WAF inspected, with the rules they matched */
export function WafTrail({ observe }) {
  const [only, setOnly] = useState('matched');
  const [open, setOpen] = useState(null);
  const params = Object.fromEntries(Object.entries({ only, limit: 50 }).filter(([, v]) => v));
  const { first, rows, more } = usePagedLog('cloudapim_waf_trail_log', observe, params, [only]);
  return (
    <Card
      title="WAF trail"
      description="The requests the rules of the WAF inspected, and the rules they matched."
      actions={
        <Select
          className="sm"
          value={only}
          onChange={setOnly}
          options={[
            { value: 'matched', label: 'Matched a rule' },
            { value: 'blocked', label: 'Blocked' },
            { value: 'would_block', label: 'Would block (monitoring)' },
            { value: '', label: 'Every inspected request' },
          ]}
        />
      }
    >
      {first.loading && !first.data && <Loading />}
      {first.data && rows.length === 0 && <div className="faint small">Nothing in this period.</div>}
      {rows.length > 0 && (
        <div className="stack tight">
          <table className="table compact events">
            <thead>
              <tr>
                <th>Time</th>
                <th>Server</th>
                <th>Status</th>
                <th>Outcome</th>
                <th>Rules</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((r) => (
                <tr key={r.id} className="clickable" onClick={() => setOpen(r.id)}>
                  <td className="nowrap small">{fmtDate(r.ts)}</td>
                  <td className="small truncate" style={{ maxWidth: 220 }}>
                    {(r.route_name || '').replace(/^MCP Studio - [^-]+ - /, '')}
                  </td>
                  <td>{r.status ? <Badge kind={statusKind(r.status)}>{r.status}</Badge> : '—'}</td>
                  <td className="small">{r.blocked ? (r.blocking ? <Badge kind="negative">blocked</Badge> : <Badge kind="warning">would block</Badge>) : <span className="faint">passed</span>}</td>
                  <td className="mono small truncate" style={{ maxWidth: 280 }}>
                    {(r.rule_ids || []).join(', ')}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          {more && (
            <div className="row end">
              <button className="btn sm" onClick={more}>
                More
              </button>
            </div>
          )}
        </div>
      )}
      <RawDrawer title="WAF inspection" query="cloudapim_waf_trail_detail" id={open} onClose={() => setOpen(null)} observe={observe} />
    </Card>
  );
}
