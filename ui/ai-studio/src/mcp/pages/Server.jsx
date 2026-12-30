import { useEffect, useMemo, useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Card, Checks, CopyButton, ErrorAlert, Field, LinesInput, Loading, PageHeader, Readonly, Segmented, Select, Tabs, TextArea, TextInput, Toggle, useAsync, useConfirm, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';
import { useQueryState, useRouter } from '../../lib/router';
import { appOf, ServerPlayground } from '../components/playground';
import { connectSnippets } from '../lib/snippets';
import { ThreatStudioCard } from '../components/threatstudio';
import { PublishTab } from '../components/publish';
import { PromptsTab, ResourcesTab } from '../components/servercontent';

const TABS = [
  { value: 'connect', label: 'Connect' },
  { value: 'tools', label: 'Tools' },
  { value: 'prompts', label: 'Prompts' },
  { value: 'resources', label: 'Resources' },
  { value: 'security', label: 'Security' },
  { value: 'playground', label: 'Playground' },
  { value: 'publish', label: 'Publish' },
  { value: 'settings', label: 'Settings' },
];

function ConnectTab({ server }) {
  const { workspace } = useWorkspace();
  const keys = useAsync(() => backend.run('keys.list', workspace.id), [workspace.id]);
  const oauth = server.auth.mode === 'oauth' || server.auth.mode === 'public';
  const usable = (keys.data || []).filter((k) => k.servers.includes(server.id));
  const [keyId, setKeyId] = useState(null);
  const key = usable.find((k) => k.client_id === keyId) || usable[0] || null;
  const snippets = useMemo(() => connectSnippets({ name: server.slug, url: server.url, key, oauth }), [server, key, oauth]);
  const [client, setClient] = useState('claude-code');
  const current = snippets.find((s) => s.id === client) || snippets[0];
  return (
    <div className="stack">
      <Card title="Endpoint" description={oauth ? 'Clients sign their user in with the identity provider of the server: they only need its URL.' : 'Clients call it with an API key of the workspace that is given this server.'}>
        {(server.urls || [server.url]).map((u) => (
          <div key={u} className="readonly mono row between" style={{ marginBottom: 6 }}>
            <span className="truncate">{u}</span>
            <CopyButton text={u} />
          </div>
        ))}
        <div className="row" style={{ marginTop: 10, gap: 8 }}>
          <Badge kind={oauth ? 'info' : ''}>{server.auth.mode === 'public' ? 'Public' : server.auth.mode === 'oauth' && (server.auth.public_tools || []).length > 0 ? 'OAuth2 + open tools' : oauth ? 'OAuth2' : 'API keys'}</Badge>
          <Badge>{server.protocol_version || '2025-11-25'}</Badge>
          {server.enabled ? <Badge kind="positive" dot>Live</Badge> : <Badge dot>Disabled</Badge>}
        </div>
      </Card>
      <Card
        title="Connect a client"
        actions={
          !oauth && usable.length > 0 ? (
            <Select value={key ? key.client_id : ''} onChange={setKeyId} options={usable.map((k) => ({ value: k.client_id, label: k.name }))} />
          ) : null
        }
      >
        {!oauth && usable.length === 0 && <div className="alert info">No API key can call this server yet: create one in API keys and give it this server.</div>}
        <div className="snippet">
          <Tabs value={current.id} onChange={setClient} tabs={snippets.map((s) => ({ value: s.id, label: s.label }))} />
          <div className="snippet-code">
            <CopyButton text={current.code} title="Copy" />
            <pre>
              <code>{current.code}</code>
            </pre>
          </div>
        </div>
      </Card>
    </div>
  );
}

// the tools of a source as the server exposes them: a prefix, the tools kept, names of their own
function SourceExposure({ entry, source, upstream, onChange, onRemove, write, defaultOpen }) {
  const [open, setOpen] = useState(!!defaultOpen);
  const [q, setQ] = useState('');
  const kept = entry.tools; // null: every tool
  const names = upstream.map((t) => t.name);
  const keptCount = kept === null || kept === undefined ? names.length : kept.filter((n) => names.includes(n)).length;
  const renamed = Object.keys(entry.rename || {}).length;
  const toggle = (name, on) => {
    const base = kept === null || kept === undefined ? names : kept;
    const next = on ? [...new Set([...base, name])] : base.filter((n) => n !== name);
    onChange({ ...entry, tools: next.length === names.length ? null : next });
  };
  const shown = upstream.filter((t) => !q || `${t.name} ${t.description || ''}`.toLowerCase().includes(q.toLowerCase()));
  const setShown = (on) => {
    const shownNames = shown.map((t) => t.name);
    const base = kept === null || kept === undefined ? names : kept;
    const next = on ? [...new Set([...base, ...shownNames])] : base.filter((n) => !shownNames.includes(n));
    onChange({ ...entry, tools: next.length === names.length ? null : next });
  };
  return (
    <div className={`source-exposure ${open ? 'open' : 'folded'}`}>
      <div className="row between source-head" onClick={() => setOpen(!open)}>
        <div className="row" style={{ gap: 10, minWidth: 0 }}>
          <span className={`fold-chevron ${open ? 'open' : ''}`}>
            <Icon name="chevron" />
          </span>
          <div style={{ minWidth: 0 }}>
            <strong>{source ? source.name : entry.id}</strong>
            <div className="faint small mono truncate">{source ? source.url : ''}</div>
          </div>
        </div>
        <div className="row" style={{ gap: 8 }} onClick={(e) => e.stopPropagation()}>
          {entry.prefix && <Badge>{entry.prefix}…</Badge>}
          {renamed > 0 && <Badge>{renamed} renamed</Badge>}
          <span className="faint small nowrap">{upstream.length > 0 ? `${keptCount} / ${upstream.length} tools` : 'tools not read yet'}</span>
          {write && (
            <button className="btn sm ghost" onClick={onRemove} title="Remove from this server">
              <Icon name="trash" />
            </button>
          )}
        </div>
      </div>
      {open && (
        <>
          <Field label="Prefix" hint="Put before the name of each of its tools, so two sources never serve the same name.">
            <TextInput value={entry.prefix || ''} onChange={(prefix) => onChange({ ...entry, prefix })} placeholder="github__" disabled={!write} />
          </Field>
          {upstream.length > 8 && (
            <div className="row" style={{ gap: 8 }}>
              <input className="input small grow" placeholder={`Search ${upstream.length} tools`} value={q} onChange={(e) => setQ(e.target.value)} />
              {write && (
                <>
                  <button className="btn sm" onClick={() => setShown(true)}>
                    Serve {q ? 'these' : 'all'}
                  </button>
                  <button className="btn sm" onClick={() => setShown(false)}>
                    Serve none{q ? ' of these' : ''}
                  </button>
                </>
              )}
            </div>
          )}
          {upstream.length > 0 && (
            <div className="source-tools">
              <table className="table compact">
                <thead>
                  <tr>
                    <th>Served</th>
                    <th>Tool</th>
                    <th>Exposed as</th>
                  </tr>
                </thead>
                <tbody>
                  {shown.map((t) => {
                    const on = kept === null || kept === undefined || kept.includes(t.name);
                    return (
                      <tr key={t.name}>
                        <td>
                          <input type="checkbox" checked={on} disabled={!write} onChange={(e) => toggle(t.name, e.target.checked)} />
                        </td>
                        <td className="mono small" title={t.description || ''}>
                          {t.name}
                          {t.has_app && (
                            <Badge kind="info" title="Its result shows in an app">
                              App
                            </Badge>
                          )}
                        </td>
                        <td>
                          <input
                            className="input mono small"
                            value={(entry.rename || {})[t.name] || ''}
                            placeholder={`${entry.prefix || ''}${t.name}`}
                            disabled={!write || !on}
                            onChange={(e) => {
                              const rename = { ...(entry.rename || {}) };
                              if (e.target.value.trim()) rename[t.name] = e.target.value.trim();
                              else delete rename[t.name];
                              onChange({ ...entry, rename });
                            }}
                          />
                        </td>
                      </tr>
                    );
                  })}
                  {shown.length === 0 && (
                    <tr>
                      <td colSpan={3} className="faint small">
                        No tool matches.
                      </td>
                    </tr>
                  )}
                </tbody>
              </table>
            </div>
          )}
        </>
      )}
    </div>
  );
}

function ToolsTab({ server, onSaved }) {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const write = can('config:write');
  const sources = useAsync(() => backend.run('sources.list', workspace.id), [workspace.id]);
  const functions = useAsync(() => backend.run('functions.list', workspace.id), [workspace.id]);
  const [entries, setEntries] = useState(server.sources);
  const [picked, setPicked] = useState(server.functions);
  const [upstreams, setUpstreams] = useState({});
  const [saving, setSaving] = useState(false);
  const preview = useAsync(() => backend.run('servers.preview', workspace.id, { sid: server.id, body: {} }), [workspace.id, server.id]);

  // what each source serves, to pick and rename its tools
  useEffect(() => {
    (sources.data || [])
      .filter((s) => entries.some((e) => e.id === s.id) && !upstreams[s.id])
      .forEach((s) =>
        backend
          .run('sources.probe', workspace.id, { body: s })
          .then((p) => setUpstreams((u) => ({ ...u, [s.id]: p.ok ? p.tools : [] })))
          .catch(() => setUpstreams((u) => ({ ...u, [s.id]: [] })))
      );
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sources.data, entries]);

  const available = (sources.data || []).filter((s) => !entries.some((e) => e.id === s.id));
  const save = () => {
    setSaving(true);
    backend
      .run('servers.update', workspace.id, { sid: server.id, body: { sources: entries, functions: picked } })
      .then((saved) => {
        toast.success('Tools saved');
        onSaved(saved);
        preview.reload();
      })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };
  return (
    <div className="stack">
      <Card
        title="Sources"
        description="The MCP servers and APIs this server serves the tools of."
        actions={
          write && available.length > 0 ? (
            <Select value="" onChange={(id) => id && setEntries([...entries, { id, prefix: '', rename: {}, tools: null }])} options={available.map((s) => ({ value: s.id, label: s.name }))} placeholder="Add a source" />
          ) : null
        }
      >
        {entries.length === 0 && <div className="muted">No source: this server only serves its functions.</div>}
        <div className="stack">
          {entries.map((e, idx) => (
            <SourceExposure
              key={e.id}
              entry={e}
              write={write}
              source={(sources.data || []).find((s) => s.id === e.id)}
              upstream={upstreams[e.id] || []}
              onChange={(next) => setEntries(entries.map((x, i) => (i === idx ? next : x)))}
              onRemove={() => setEntries(entries.filter((_, i) => i !== idx))}
              defaultOpen={!server.sources.some((x) => x.id === e.id)}
            />
          ))}
        </div>
      </Card>
      <Card title="Functions" description="The tools of the workspace this server serves as well.">
        {(functions.data || []).length === 0 ? (
          <div className="muted">No function in the workspace yet: write some in Functions.</div>
        ) : (
          <div className="checks">
            {(functions.data || []).map((f) => (
              <label key={f.id} className="check">
                <input type="checkbox" disabled={!write} checked={picked.includes(f.id)} onChange={(e) => setPicked(e.target.checked ? [...picked, f.id] : picked.filter((x) => x !== f.id))} />
                <span className="mono">{f.name}</span>
                {f.version && <Badge title="A copy made for this version of a published server">{f.version}</Badge>}
                {f.app && (
                  <Badge kind="info" title="Its result shows in an app">
                    App
                  </Badge>
                )}{' '}
                <span className="faint small truncate">{f.description}</span>
              </label>
            ))}
          </div>
        )}
      </Card>
      {write && (
        <div className="row">
          <button className="btn primary" disabled={saving} onClick={save}>
            {saving ? 'Saving…' : 'Save'}
          </button>
        </div>
      )}
      <Card title="What a client sees" description="The tools of the server once prefixes, selections and names are applied.">
        {preview.loading && <Loading />}
        <ErrorAlert error={preview.error} />
        {preview.data && preview.data.collisions.length > 0 && (
          <div className="alert warning">
            Served twice, only the first one is ever called: <span className="mono">{preview.data.collisions.join(', ')}</span>.
          </div>
        )}
        {preview.data && (
          <table className="table">
            <tbody>
              {preview.data.tools.map((t, i) => (
                <tr key={`${t.name}-${i}`}>
                  <td className="mono">
                    {t.name}
                    {appOf(t) && (
                      <Badge kind="info" title={`Its result shows in ${appOf(t)}`}>
                        App
                      </Badge>
                    )}
                  </td>
                  <td className="muted small">{t.description}</td>
                </tr>
              ))}
              {preview.data.tools.length === 0 && (
                <tr>
                  <td className="faint">No tool yet</td>
                </tr>
              )}
            </tbody>
          </table>
        )}
      </Card>
    </div>
  );
}

function ScopesEditor({ value, onChange, tools, disabled }) {
  return (
    <table className="table compact">
      <thead>
        <tr>
          <th>Tool</th>
          <th>Scopes it requires</th>
        </tr>
      </thead>
      <tbody>
        {tools.map((t) => (
          <tr key={t.name}>
            <td className="mono small">{t.name}</td>
            <td>
              <input
                className="input mono small"
                value={(value[t.name] || []).join(', ')}
                placeholder="open to every client"
                disabled={disabled}
                onChange={(e) => {
                  const next = { ...value };
                  const scopes = e.target.value.split(/[\s,]+/).map((s) => s.trim()).filter(Boolean);
                  if (scopes.length) next[t.name] = scopes;
                  else delete next[t.name];
                  onChange(next);
                }}
              />
            </td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

// a limit: a number, or nothing for no limit
function LimitInput({ value, onChange, placeholder = 'no limit' }) {
  return (
    <input
      className="input"
      type="number"
      min="1"
      value={value || ''}
      placeholder={placeholder}
      onChange={(e) => {
        const n = Number(e.target.value);
        onChange(n > 0 ? n : null);
      }}
    />
  );
}

// the defaults offered when quotas are turned on, those of a server published in ChatGPT
const SERVER_QUOTAS = { throttling_quota: 50, daily_quota: 50000, monthly_quota: 1000000 };
const CALLER_QUOTAS = { by: 'ip', expression: '${req.ip}', throttling_quota: 5, daily_quota: 10000, monthly_quota: 300000 };

/**
 * The quotas of a server, on its route: all its callers together (a ceiling the server never goes past, whoever
 * calls it), each caller (by its address or by what an expression reads of the request), and https only. Bans and
 * attacks are the Threat Studio's.
 */
function QuotasCard({ value, onChange }) {
  const quotas = value.quotas || {};
  const caller = value.caller_quotas || {};
  const setQuotas = (patch) => onChange({ ...value, quotas: { ...quotas, ...patch } });
  const setCaller = (patch) => onChange({ ...value, caller_quotas: { ...caller, ...patch } });
  const turnOn = (current, defaults) => {
    const empty = !current.throttling_quota && !current.daily_quota && !current.monthly_quota;
    return { ...(empty ? defaults : {}), enabled: true };
  };
  return (
    <Card title="Quotas" description="Calls the server takes, counted by the gateway before anything else runs. Bans and attacks are handled by the Threat Studio.">
      <div className="stack">
        <div className="stack tight">
          <label className="check">
            <Toggle value={!!quotas.enabled} onChange={(on) => setQuotas(on ? turnOn(quotas, SERVER_QUOTAS) : { enabled: false })} />
            <strong>All callers together</strong>
            <span className="faint small">a ceiling for the whole server, whoever calls it</span>
          </label>
          {quotas.enabled && (
            <div className="grid cols-3">
              <Field label="Per second">
                <LimitInput value={quotas.throttling_quota} onChange={(throttling_quota) => setQuotas({ throttling_quota })} />
              </Field>
              <Field label="Per day">
                <LimitInput value={quotas.daily_quota} onChange={(daily_quota) => setQuotas({ daily_quota })} />
              </Field>
              <Field label="Per month">
                <LimitInput value={quotas.monthly_quota} onChange={(monthly_quota) => setQuotas({ monthly_quota })} />
              </Field>
            </div>
          )}
        </div>
        <div className="stack tight">
          <label className="check">
            <Toggle value={!!caller.enabled} onChange={(on) => setCaller(on ? turnOn(caller, CALLER_QUOTAS) : { enabled: false })} />
            <strong>Each caller</strong>
            <span className="faint small">the share of one caller, so one never takes everything</span>
          </label>
          {caller.enabled && (
            <>
              <div className="grid cols-2">
                <Field label="A caller is" hint="Assistants call from a few shared addresses: count their users by what they send, as ChatGPT names its user in x-openai-subject.">
                  <Select
                    value={caller.by || 'ip'}
                    onChange={(by) => setCaller({ by, expression: by === 'ip' ? '${req.ip}' : caller.expression && caller.expression !== '${req.ip}' ? caller.expression : '${req.headers.x-openai-subject}' })}
                    options={[
                      { value: 'ip', label: 'Its IP address' },
                      { value: 'expression', label: 'What an expression reads of the request' },
                    ]}
                  />
                </Field>
                {caller.by === 'expression' && (
                  <Field label="Expression" hint="An Otoroshi expression: ${req.headers.name}, ${req.ip}, ${apikey.id}…">
                    <TextInput className="mono" value={caller.expression || ''} onChange={(expression) => setCaller({ expression })} />
                  </Field>
                )}
              </div>
              <div className="grid cols-3">
                <Field label="Per second">
                  <LimitInput value={caller.throttling_quota} onChange={(throttling_quota) => setCaller({ throttling_quota })} />
                </Field>
                <Field label="Per day">
                  <LimitInput value={caller.daily_quota} onChange={(daily_quota) => setCaller({ daily_quota })} />
                </Field>
                <Field label="Per month">
                  <LimitInput value={caller.monthly_quota} onChange={(monthly_quota) => setCaller({ monthly_quota })} />
                </Field>
              </div>
            </>
          )}
        </div>
        <label className="check">
          <Toggle value={!!value.force_https} onChange={(force_https) => onChange({ ...value, force_https })} />
          <strong>HTTPS only</strong>
          <span className="faint small">a call in plain http is redirected to https</span>
        </label>
      </div>
    </Card>
  );
}

function SecurityTab({ server, onSaved }) {
  const { workspace, info } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const write = can('config:write');
  const [form, setForm] = useState(() => ({
    auth: { ...server.auth },
    tool_scopes: server.tool_scopes,
    tool_rate_limits: server.tool_rate_limits,
    allowed_ip_addresses: server.allowed_ip_addresses,
    blocked_ip_addresses: server.blocked_ip_addresses,
    protection: server.protection,
  }));
  const [saving, setSaving] = useState(false);
  const preview = useAsync(() => backend.run('servers.preview', workspace.id, { sid: server.id, body: {} }), [workspace.id, server.id]);
  const providers = useAsync(() => backend.run('identity.list', workspace.id), [workspace.id]);
  const set = (patch) => setForm({ ...form, ...patch });
  const setAuth = (patch) => setForm({ ...form, auth: { ...form.auth, ...patch } });
  const save = () => {
    setSaving(true);
    backend
      .run('servers.update', workspace.id, { sid: server.id, body: form })
      .then((saved) => {
        toast.success('Security saved');
        onSaved(saved);
      })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };
  const tools = (preview.data && preview.data.tools) || [];
  return (
    <fieldset disabled={!write} className="bare stack">
      <Card title="Authentication" description="How the clients of the server prove who they are.">
        <Segmented
          options={[
            { value: 'apikey', label: 'API keys' },
            { value: 'oauth', label: 'OAuth2 (MCP standard)' },
            { value: 'public', label: 'Public' },
          ]}
          value={form.auth.mode}
          onChange={(mode) => setAuth({ mode })}
        />
        {form.auth.mode === 'public' && (
          <div className="alert warning" style={{ marginTop: 14 }}>
            Anyone can call the server, without a key or a sign in: only for public data, never for the data or the actions of a user. The IP lists, the rate limits and the Threat Studio still apply.
          </div>
        )}
        {form.auth.mode === 'oauth' && (
          <div className="stack" style={{ marginTop: 14 }}>
            <Field label="Identity provider" hint="The OAuth2 / OIDC server (Keycloak, Auth0, Entra ID…) the clients sign their users in with. Add one in Identity.">
              <Select
                value={form.auth.identity_provider || ''}
                onChange={(identity_provider) => setAuth({ identity_provider })}
                options={(providers.data || []).map((p) => ({ value: p.id, label: p.name }))}
                placeholder="Pick an identity provider"
              />
            </Field>
            <div className="grid cols-2">
              <Field label="Check the audience" hint="Tokens must be issued for this server (RFC 8707): a token of another server is refused. Opaque tokens need the token introspection for it.">
                <Toggle value={!!form.auth.validate_audience} onChange={(validate_audience) => setAuth({ validate_audience })} />
              </Field>
              <Field label="Opaque tokens" hint="The identity provider gives tokens that are not JWT: they are checked with it.">
                <Toggle value={!!form.auth.opaque_token} onChange={(opaque_token) => setAuth({ opaque_token })} />
              </Field>
            </div>
            {form.auth.opaque_token && (
              <Field label="Use token introspection" hint="RFC 7662 introspection rather than userinfo.">
                <Toggle value={!!form.auth.use_introspection} onChange={(use_introspection) => setAuth({ use_introspection })} />
              </Field>
            )}
            <Field label="Protected resource metadata" hint="Where clients discover the identity provider of the server (RFC 9728).">
              <Readonly value={server.auth.prm_url} />
            </Field>
            <Field
              label="Open to everyone (hybrid)"
              hint="These tools answer without signing in; the others need the user to sign in. A client that has not signed in only sees these, ChatGPT sees them all and asks the user to link their account when needed (a mixed app)."
            >
              {tools.length === 0 ? (
                <div className="faint small">No tool yet.</div>
              ) : (
                <Checks options={tools.map((t) => ({ value: t.name, label: t.name }))} value={form.auth.public_tools || []} onChange={(public_tools) => setAuth({ public_tools })} />
              )}
            </Field>
          </div>
        )}
      </Card>
      <Card title="Scopes" description="A tool reserved to some scopes is only offered to the clients granted all of them: by their OAuth2 token, or by their API key.">
        {tools.length === 0 ? <div className="muted">No tool yet.</div> : <ScopesEditor value={form.tool_scopes} onChange={(tool_scopes) => set({ tool_scopes })} tools={tools} disabled={!write} />}
      </Card>
      <Card title="Rate limits" description="Calls per minute and per client (API key, user, token or IP address) a tool accepts. Empty: no limit.">
        {tools.length === 0 ? (
          <div className="muted">No tool yet.</div>
        ) : (
          <table className="table compact">
            <tbody>
              {tools.map((t) => (
                <tr key={t.name}>
                  <td className="mono small">{t.name}</td>
                  <td style={{ width: 200 }}>
                    <input
                      className="input small"
                      type="number"
                      min="0"
                      value={form.tool_rate_limits[t.name] || ''}
                      placeholder="unlimited"
                      onChange={(e) => {
                        const next = { ...form.tool_rate_limits };
                        const n = Number(e.target.value);
                        if (n > 0) next[t.name] = n;
                        else delete next[t.name];
                        set({ tool_rate_limits: next });
                      }}
                    />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </Card>
      {form.protection && <QuotasCard value={form.protection} onChange={(protection) => set({ protection })} />}
      <Card title="Network" description="Addresses or CIDR ranges, one per line.">
        <div className="grid cols-2">
          <Field label="Only from">
            <LinesInput value={form.allowed_ip_addresses} onChange={(allowed_ip_addresses) => set({ allowed_ip_addresses })} rows={3} placeholder="10.0.0.0/8" />
          </Field>
          <Field label="Never from">
            <LinesInput value={form.blocked_ip_addresses} onChange={(blocked_ip_addresses) => set({ blocked_ip_addresses })} rows={3} />
          </Field>
        </div>
      </Card>
      {info && info.integrations && info.integrations.threat_studio && <ThreatStudioCard workspace={workspace} canWrite={write} />}
      {write && (
        <div className="row">
          <button className="btn primary" disabled={saving || (form.auth.mode === 'oauth' && !form.auth.identity_provider)} onClick={save}>
            {saving ? 'Saving…' : 'Save'}
          </button>
        </div>
      )}
    </fieldset>
  );
}

// a host as people paste it: https://MCP.example.com:443/mcp -> mcp.example.com
const hostOf = (raw) => raw.trim().toLowerCase().replace(/^[a-z]+:\/\//, '').split(/[/?#]/)[0].split(':')[0];
const HOST = /^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$/;
// the url of the server on another host: its main url with that host
function urlOnHost(url, host) {
  try {
    const u = new URL(url);
    u.hostname = host;
    return u.toString();
  } catch (e) {
    return host;
  }
}

// the addresses of a server: its main one, given by the studio, and hosts of your own, added or removed at any time
function AddressesCard({ server, value, onChange, write }) {
  const [draft, setDraft] = useState('');
  const host = hostOf(draft);
  const valid = HOST.test(host) && !value.includes(host);
  const add = () => {
    if (!valid) return;
    onChange([...value, host]);
    setDraft('');
  };
  return (
    <Card title="Addresses" description="Where clients reach the server. Add hosts of your own (point their DNS at the gateway): the server answers on each with the same paths, and an address can move from a server to another one.">
      <div className="stack tight">
        <div className="row between address-row">
          <span className="mono small truncate">{server.url}</span>
          <div className="row" style={{ gap: 6 }}>
            <Badge>main</Badge>
            <CopyButton text={server.url} />
          </div>
        </div>
        {value.map((h) => (
          <div key={h} className="row between address-row">
            <span className="mono small truncate">{urlOnHost(server.url, h)}</span>
            <div className="row" style={{ gap: 6 }}>
              {!(server.domains || []).includes(h) && <Badge kind="info">not saved yet</Badge>}
              <CopyButton text={urlOnHost(server.url, h)} />
              {write && (
                <button className="btn sm ghost" title={`Remove ${h}`} onClick={() => onChange(value.filter((x) => x !== h))}>
                  <Icon name="trash" />
                </button>
              )}
            </div>
          </div>
        ))}
        {write && (
          <div className="row" style={{ gap: 8, marginTop: 6 }}>
            <TextInput
              className="mono grow"
              value={draft}
              onChange={setDraft}
              placeholder="mcp.example.com"
              onKeyDown={(e) => {
                if (e.key === 'Enter') {
                  e.preventDefault();
                  add();
                }
              }}
            />
            <button className="btn" disabled={!valid} onClick={add}>
              <Icon name="plus" />
              Add the address
            </button>
          </div>
        )}
        {draft.trim() && !valid && <div className="faint small">{value.includes(host) ? 'Already an address of the server.' : 'A host name: mcp.example.com.'}</div>}
      </div>
    </Card>
  );
}

function SettingsTab({ server, onSaved }) {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const confirm = useConfirm();
  const { navigate } = useRouter();
  const write = can('config:write');
  const [form, setForm] = useState(() => ({
    name: server.name,
    description: server.description,
    slug: server.slug,
    enabled: server.enabled,
    instructions: server.instructions,
    protocol_version: server.protocol_version || '',
    expose_as_meta: server.expose_as_meta,
    meta_semantic_search: server.meta_semantic_search,
    capture_payloads: server.capture_payloads,
    audit_http_request: server.audit_http_request,
    domains: server.domains || [],
  }));
  const [saving, setSaving] = useState(false);
  const set = (patch) => setForm({ ...form, ...patch });
  const save = () => {
    setSaving(true);
    backend
      .run('servers.update', workspace.id, { sid: server.id, body: { ...form, protocol_version: form.protocol_version || null } })
      .then((saved) => {
        toast.success('Server saved');
        onSaved(saved);
      })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };
  const remove = () =>
    confirm({ title: `Delete ${server.name}?`, message: 'It stops answering right away, and its route is deleted.', danger: true, confirmLabel: 'Delete the server' }).then(
      (ok) =>
        ok &&
        backend
          .run('servers.delete', workspace.id, { sid: server.id })
          .then(() => navigate(`/workspaces/${workspace.id}/servers`, { replace: true }))
          .catch(toast.error)
    );
  return (
    <fieldset disabled={!write} className="bare stack">
      <Card title="Server">
        <div className="grid cols-2">
          <Field label="Name">
            <TextInput value={form.name} onChange={(name) => set({ name })} />
          </Field>
          <Field label="Slug" hint="Changing it changes the URL of the server.">
            <TextInput value={form.slug} onChange={(slug) => set({ slug: slug.toLowerCase() })} />
          </Field>
        </div>
        <Field label="Description">
          <TextInput value={form.description} onChange={(description) => set({ description })} />
        </Field>
        <Field label="Enabled">
          <Toggle value={form.enabled} onChange={(enabled) => set({ enabled })} />
        </Field>
      </Card>
      <AddressesCard server={server} value={form.domains} onChange={(domains) => set({ domains })} write={write} />
      <Card title="Instructions" description="What the server tells the clients about using it, that they give their model: when to use which tool, in what order.">
        <TextArea value={form.instructions} onChange={(instructions) => set({ instructions })} rows={5} placeholder="Search the knowledge base before opening a ticket. Always confirm with the user before closing one." />
      </Card>
      <Card title="Protocol">
        <div className="grid cols-2">
          <Field label="MCP version" hint="2025-11-25 is what every client speaks. 2026-07-28 is stateless and still serves the older clients.">
            <Select
              value={form.protocol_version}
              onChange={(protocol_version) => set({ protocol_version })}
              options={[
                { value: '', label: '2025-11-25 (default)' },
                { value: '2026-07-28', label: '2026-07-28 (stateless)' },
              ]}
            />
          </Field>
          <Field label="Meta tools" hint="For servers with many tools: a few tools to search, describe and call them, instead of the whole list.">
            <Toggle value={form.expose_as_meta} onChange={(expose_as_meta) => set({ expose_as_meta })} />
          </Field>
        </div>
      </Card>
      <Card title="Audit trail" description="Every call of the server is audited: who called which tool, with which client, how long it took and how it ended.">
        <Field label="Keep the arguments and the results" hint="For the audit trail of the server. Arguments are redacted when the zero-trust redaction of the server is on; mind the personal data your tools handle.">
          <Toggle value={!!form.capture_payloads} onChange={(capture_payloads) => set({ capture_payloads })} />
        </Field>
        <Field label="Keep the HTTP request" hint="Method, address, query and headers of each call, as they reached the gateway. The values holding a credential (authorization, cookies, keys, tokens) are masked.">
          <Toggle value={!!form.audit_http_request} onChange={(audit_http_request) => set({ audit_http_request })} />
        </Field>
      </Card>
      {write && (
        <div className="row between">
          <button className="btn primary" disabled={!form.name.trim() || saving} onClick={save}>
            {saving ? 'Saving…' : 'Save'}
          </button>
          <button className="btn danger" onClick={remove}>
            Delete the server
          </button>
        </div>
      )}
    </fieldset>
  );
}

export function ServerPage({ sub }) {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const server = useAsync(() => backend.run('servers.get', workspace.id, { sid: sub }), [workspace.id, sub]);
  const [query, setQuery] = useQueryState();
  const tab = query.tab || 'connect';
  const setTab = (t) => setQuery({ tab: t });
  const [current, setCurrent] = useState(null);
  useEffect(() => setCurrent(server.data), [server.data]);
  const tabs = TABS.filter((t) => t.value !== 'playground' || can('chat:use'));
  if (!current) {
    return <div className="content">{server.loading ? <Loading /> : <ErrorAlert error={server.error} />}</div>;
  }
  return (
    <div className="content">
      <PageHeader title={current.name} description={current.description || current.url} />
      <Tabs tabs={tabs} value={tab} onChange={setTab} />
      <div style={{ marginTop: 18 }}>
        {tab === 'connect' && <ConnectTab server={current} />}
        {tab === 'tools' && <ToolsTab server={current} onSaved={setCurrent} />}
        {tab === 'prompts' && <PromptsTab key={current.id} server={current} onSaved={setCurrent} />}
        {tab === 'resources' && <ResourcesTab key={current.id} server={current} onSaved={setCurrent} />}
        {tab === 'security' && <SecurityTab key={current.id} server={current} onSaved={setCurrent} />}
        {tab === 'playground' && <ServerPlayground workspace={workspace} server={current} />}
        {tab === 'publish' && <PublishTab server={current} onSaved={setCurrent} />}
        {tab === 'settings' && <SettingsTab key={current.id} server={current} onSaved={setCurrent} />}
      </div>
    </div>
  );
}
