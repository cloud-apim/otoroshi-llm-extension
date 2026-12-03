import { useMemo } from 'react';
import { Empty, ErrorAlert, Loading, Select, useAsync } from '../../components/ui';
import { Icon } from '../../components/icons';
import { PeriodPicker, RefreshControl, useTimeView } from '../../components/timeview';
import { seriesColor } from '../../components/charts';
import { NoExporterError, PERIODS } from '../../lib/analytics';
import { backend } from '../../lib/backend';
import { useQueryState } from '../../lib/router';
import { fmtNumber } from '../../lib/format';

/**
 * A query of the activity of a workspace, narrowed by the studio api to its servers (or to the one `server` names) and
 * to its tenant. The gateway queries and the zero-trust ones count one server at a time.
 */
export async function mcpQuery(wsId, query, { period = '24h', server, params = {}, filters = {}, compare = false, bucket } = {}) {
  const range = /^(\d+)_(\d+)$/.exec(period || '');
  const p = PERIODS.find((x) => x.value === period) || PERIODS[1];
  const f = range ? { from: new Date(Number(range[1])).toISOString(), to: new Date(Number(range[2])).toISOString() } : { from: p.from, to: 'now' };
  try {
    return await backend.run('analytics.query', wsId, { body: { query, params, filters: { ...f, ...filters }, compare, server: server || undefined, ...(bucket ? { bucket } : {}) } });
  } catch (e) {
    if (e.status === 412) throw new NoExporterError('no active user analytics exporter');
    throw e;
  }
}

/** the period, the server and the refresh of an observability page, kept in its url */
export function useObserve(view, defaultPeriod = '24h') {
  const [query, setQuery] = useQueryState();
  const tv = useTimeView(`mcp-${view}`, query, setQuery, defaultPeriod);
  const apikey = query.apikey || '';
  return {
    ...tv,
    server: query.server || '',
    setServer: (server) => setQuery({ server: server || null }),
    // the activity of one api key (the button of the keys page)
    apikey,
    setApikey: (k) => setQuery({ apikey: k || null }),
    filters: apikey ? { apikey_id: apikey } : {},
    query,
    setQuery,
  };
}

// the api key the activity is narrowed to, and a way back to every key
function KeyFilter({ workspace, observe }) {
  const keys = useAsync(() => (observe.apikey ? backend.run('keys.list', workspace.id).catch(() => []) : Promise.resolve([])), [workspace.id, observe.apikey]);
  if (!observe.apikey) return null;
  const key = (keys.data || []).find((k) => k.client_id === observe.apikey);
  return (
    <span className="key-filter" title={`Only the calls made with the API key ${observe.apikey}`}>
      <span className="faint small">API key</span>
      <strong className="small">{key ? key.name : observe.apikey}</strong>
      {key && key.owner && <span className="faint small">{key.owner}</span>}
      <button className="btn sm ghost icon" onClick={() => observe.setApikey(null)} title="Every key">
        <Icon name="x" />
      </button>
    </span>
  );
}

export function ObserveBar({ workspace, observe, loading, loadedAt, onRefresh, serverRequired = false }) {
  const servers = useAsync(() => backend.run('servers.list', workspace.id), [workspace.id]);
  const options = [...(serverRequired ? [] : [{ value: '', label: 'Every server' }]), ...(servers.data || []).map((s) => ({ value: s.id, label: s.name }))];
  return (
    <div className="row" style={{ gap: 10, flexWrap: 'wrap' }}>
      <KeyFilter workspace={workspace} observe={observe} />
      <Select value={observe.server} onChange={observe.setServer} options={options} placeholder={serverRequired ? 'Pick a server' : undefined} />
      <PeriodPicker value={observe.period} onChange={observe.setPeriod} />
      <RefreshControl onRefresh={onRefresh} busy={loading} auto={observe.refresh.auto} every={observe.refresh.every} onChange={observe.setRefresh} loadedAt={loadedAt} />
    </div>
  );
}

// what a page shows while its queries run or when they cannot
export function QueryState({ state, empty, children }) {
  if (state.error instanceof NoExporterError) {
    return (
      <div className="card">
        <Empty title="No analytics exporter">
          The activity of the servers is stored by an Otoroshi user analytics exporter (PostgreSQL). Add one in the Otoroshi console, under Data exporters, and the dashboards
          fill up from the next calls.
        </Empty>
      </div>
    );
  }
  if (state.error) return <ErrorAlert error={state.error} />;
  if (state.loading && !state.data) return <Loading />;
  if (empty) return <div className="card">{empty}</div>;
  return children;
}

/** a ranking as horizontal bars */
export function HBars({ items, format = fmtNumber, empty = 'Nothing in this period', max = 10, onPick }) {
  const shown = (items || []).slice(0, max);
  const top = Math.max(1, ...shown.map((i) => Number(i.value) || 0));
  if (shown.length === 0) return <div className="faint small">{empty}</div>;
  return (
    <div className="hbars">
      {shown.map((i, idx) => (
        <div key={`${i.key}-${idx}`} className={`hbar ${onPick ? 'clickable' : ''}`} onClick={onPick ? () => onPick(i) : undefined} title={`${i.label || i.key}: ${format(i.value)}`}>
          <span className="hbar-label truncate">{i.label || i.key}</span>
          <span className="hbar-track">
            <span className="hbar-fill" style={{ width: `${(100 * (Number(i.value) || 0)) / top}%` }} />
          </span>
          <span className="hbar-value">{format(i.value)}</span>
        </div>
      ))}
    </div>
  );
}

/** a split as a donut, with its legend */
export function Donut({ items, format = fmtNumber, empty = 'Nothing in this period', size = 150 }) {
  const list = (items || []).filter((i) => Number(i.value) > 0);
  const total = list.reduce((a, i) => a + Number(i.value), 0);
  const arcs = useMemo(() => {
    let acc = 0;
    return list.map((i, idx) => {
      const start = acc / total;
      acc += Number(i.value);
      const end = acc / total;
      return { ...i, start, end, color: seriesColor(idx, i.key) };
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [JSON.stringify(list), total]);
  if (list.length === 0) return <div className="faint small">{empty}</div>;
  const r = size / 2 - 8;
  const c = size / 2;
  const point = (f) => [c + r * Math.sin(2 * Math.PI * f), c - r * Math.cos(2 * Math.PI * f)];
  return (
    <div className="donut">
      <svg width={size} height={size} viewBox={`0 0 ${size} ${size}`} role="img">
        {arcs.length === 1 ? (
          <circle cx={c} cy={c} r={r} fill="none" stroke={arcs[0].color} strokeWidth="16" />
        ) : (
          arcs.map((a) => {
            const [x1, y1] = point(a.start);
            const [x2, y2] = point(a.end);
            const large = a.end - a.start > 0.5 ? 1 : 0;
            return <path key={a.key} d={`M ${x1} ${y1} A ${r} ${r} 0 ${large} 1 ${x2} ${y2}`} fill="none" stroke={a.color} strokeWidth="16"><title>{`${a.key}: ${format(a.value)}`}</title></path>;
          })
        )}
        <text x={c} y={c + 5} textAnchor="middle" className="donut-total">
          {format(total)}
        </text>
      </svg>
      <div className="donut-legend">
        {arcs.map((a) => (
          <div key={a.key} className="row" style={{ gap: 6 }}>
            <span className="dot" style={{ background: a.color }} />
            <span className="truncate grow">{a.key}</span>
            <span className="faint small">{Math.round((100 * a.value) / total)}%</span>
          </div>
        ))}
      </div>
    </div>
  );
}

/** rows of a table query: `columns` are [key, label, render?] */
export function DataTable({ items, columns, empty = 'Nothing in this period', onRow }) {
  if (!items || items.length === 0) return <div className="faint small">{empty}</div>;
  return (
    <table className="table">
      <thead>
        <tr>
          {columns.map(([k, label]) => (
            <th key={k}>{label}</th>
          ))}
        </tr>
      </thead>
      <tbody>
        {items.map((r, idx) => (
          <tr key={r.id || `${idx}`} className={onRow ? 'clickable' : ''} onClick={onRow ? () => onRow(r) : undefined}>
            {columns.map(([k, , render]) => (
              <td key={k}>{render ? render(r) : r[k] === null || r[k] === undefined ? '—' : String(r[k])}</td>
            ))}
          </tr>
        ))}
      </tbody>
    </table>
  );
}

// a top-n result as bar items
export const barsOf = (res) => ((res && res.data && res.data.items) || []).map((i) => ({ key: i.key, label: i.label || i.key, value: i.value }));
