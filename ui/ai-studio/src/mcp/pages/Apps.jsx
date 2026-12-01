import { useEffect, useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Card, Checks, Empty, ErrorAlert, Field, JsonInput, LinesInput, Loading, Modal, PageHeader, Select, Tabs, TextInput, Toggle, useAsync, useConfirm, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';
import { Link, useRouter } from '../../lib/router';
import { AppHost } from '../components/apphost';
import { CodeArea, languageOf } from '../components/codearea';
import { JsonBlock } from '../components/toolresult';
import { APP_TEMPLATES, BRIDGE_API } from '../lib/apptemplates';

const fmtSize = (bytes) => (bytes < 1024 ? `${bytes} B` : `${(bytes / 1024).toFixed(1)} KB`);

function NewAppModal({ onClose }) {
  const { workspace } = useWorkspace();
  const toast = useToast();
  const { navigate } = useRouter();
  const [name, setName] = useState('');
  const [template, setTemplate] = useState('card');
  const [saving, setSaving] = useState(false);
  const t = APP_TEMPLATES.find((x) => x.id === template);
  const create = () => {
    setSaving(true);
    backend
      .run('apps.create', workspace.id, { body: { name: name.trim(), files: t.files, sample: t.sample } })
      .then((app) => navigate(`/workspaces/${workspace.id}/apps/${app.id}`))
      .catch((e) => {
        toast.error(e);
        setSaving(false);
      });
  };
  return (
    <Modal
      open
      size="wide"
      onClose={onClose}
      title="New app"
      footer={
        <>
          <button className="btn" onClick={onClose}>
            Cancel
          </button>
          <button className="btn primary" disabled={saving || !name.trim()} onClick={create}>
            {saving ? 'Creating…' : 'Create the app'}
          </button>
        </>
      }
    >
      <Field label="Name" hint="The app is served as ui://<workspace>/<name>, you can change it later.">
        <TextInput value={name} onChange={setName} placeholder="Flight card" autoFocus />
      </Field>
      <Field label="Start from">
        <div className="starts">
          {APP_TEMPLATES.map((x) => (
            <button key={x.id} className={`start ${template === x.id ? 'active' : ''}`} onClick={() => setTemplate(x.id)}>
              <strong>{x.name}</strong>
              <span className="muted small">{x.description}</span>
            </button>
          ))}
        </div>
      </Field>
    </Modal>
  );
}

export function AppsPage({ sub }) {
  if (sub) return <AppEditor aid={sub} />;
  return <AppsList />;
}

function AppsList() {
  const { workspace } = useWorkspace();
  const can = useCan();
  const [creating, setCreating] = useState(false);
  const apps = useAsync(() => backend.run('apps.list', workspace.id), [workspace.id]);
  const list = apps.data || [];
  return (
    <div className="content">
      <PageHeader title="Apps" description="Interfaces your tools show their results in, right in the conversation of Claude, ChatGPT, VS Code and every host that supports MCP Apps.">
        {can('config:write') && (
          <button className="btn primary" onClick={() => setCreating(true)}>
            <Icon name="plus" />
            New app
          </button>
        )}
      </PageHeader>
      <ErrorAlert error={apps.error} />
      {apps.loading && !apps.data && <Loading />}
      {apps.data && list.length === 0 && (
        <div className="card">
          <Empty title="No app yet">A card for a flight, a table of orders, a chart of the week: write it here in html, preview it with a real call, and bind it to the tools that answer with it.</Empty>
        </div>
      )}
      {list.length > 0 && (
        <div className="grid cols-2">
          {list.map((a) => (
            <Link key={a.id} to={`/workspaces/${workspace.id}/apps/${a.id}`} className="card clickable app-card">
              <div className="row between">
                <strong className="truncate">{a.name}</strong>
                <span className="faint small">{fmtSize(a.size)}</span>
              </div>
              <div className="mono small muted truncate">{a.uri}</div>
              {a.description && <div className="muted small">{a.description}</div>}
              <div className="row" style={{ gap: 6, flexWrap: 'wrap' }}>
                {a.bindings.length === 0 ? (
                  <Badge>not shown by any tool yet</Badge>
                ) : (
                  a.bindings.map((b) => (
                    <Badge key={b.server} kind="info">
                      {b.server_name}: {b.tools.length} tool{b.tools.length === 1 ? '' : 's'}
                    </Badge>
                  ))
                )}
              </div>
            </Link>
          ))}
        </div>
      )}
      {creating && <NewAppModal onClose={() => setCreating(false)} />}
    </div>
  );
}

const FILE_NAME = /^[A-Za-z0-9_-][A-Za-z0-9_./-]{0,127}$/;

function FilesBar({ files, current, entry, onSelect, onAdd, onRemove, canWrite }) {
  const [adding, setAdding] = useState(null);
  const names = Object.keys(files).sort((a, b) => (a === entry ? -1 : b === entry ? 1 : a.localeCompare(b)));
  return (
    <div className="files-bar">
      {names.map((n) => (
        <button key={n} className={`file-tab ${n === current ? 'active' : ''}`} onClick={() => onSelect(n)}>
          <span className="mono">{n}</span>
          {n !== entry && canWrite && (
            <span
              className="file-remove"
              title={`Remove ${n}`}
              onClick={(e) => {
                e.stopPropagation();
                onRemove(n);
              }}
            >
              <Icon name="x" />
            </span>
          )}
        </button>
      ))}
      {canWrite &&
        (adding === null ? (
          <button className="file-tab ghost" onClick={() => setAdding('')} title="Add a file">
            <Icon name="plus" />
          </button>
        ) : (
          <input
            className="input small mono"
            autoFocus
            value={adding}
            placeholder="chart.js"
            onChange={(e) => setAdding(e.target.value)}
            onBlur={() => setAdding(null)}
            onKeyDown={(e) => {
              if (e.key === 'Escape') setAdding(null);
              if (e.key === 'Enter' && FILE_NAME.test(adding) && !adding.includes('..') && !files[adding]) {
                onAdd(adding);
                setAdding(null);
              }
            }}
          />
        ))}
    </div>
  );
}

// what the preview shows the app with: the sample of the app, or a real call of one of the tools showing it
function PreviewSource({ app, source, onChange, onRun, running }) {
  const { workspace } = useWorkspace();
  const servers = useAsync(() => backend.run('servers.list', workspace.id), [workspace.id]);
  const bound = app.bindings.flatMap((b) => b.tools.map((t) => ({ value: `${b.server}::${t}`, label: `${b.server_name} · ${t}` })));
  const options = [{ value: '', label: 'The sample of the app' }, ...bound];
  const value = source ? `${source.server}::${source.tool}` : '';
  return (
    <div className="row" style={{ gap: 8 }}>
      <Select
        value={value}
        onChange={(v) => {
          if (!v) return onChange(null);
          const [server, tool] = v.split('::');
          onChange({ server, tool, name: ((servers.data || []).find((s) => s.id === server) || {}).name });
        }}
        options={options}
      />
      {source && (
        <button className="btn sm" disabled={running} onClick={onRun} title="Call the tool for real, with the arguments of the sample">
          <Icon name="play" />
          {running ? 'Calling…' : 'Call'}
        </button>
      )}
    </div>
  );
}

function BindingsCard({ app, onSave, canWrite }) {
  const { workspace } = useWorkspace();
  const servers = useAsync(() => backend.run('servers.list', workspace.id), [workspace.id]);
  const [bindings, setBindings] = useState(() => Object.fromEntries(app.bindings.map((b) => [b.server, b.tools])));
  const [open, setOpen] = useState(null);
  const tools = useAsync(() => (open ? backend.run('servers.preview', workspace.id, { sid: open, body: {} }) : Promise.resolve(null)), [open]);
  const dirty = JSON.stringify(Object.fromEntries(app.bindings.map((b) => [b.server, b.tools]))) !== JSON.stringify(bindings);
  return (
    <Card
      title="Shown by"
      description="The tools whose results show in this app: their definition points at it, and their servers serve it."
      actions={
        canWrite &&
        dirty && (
          <button className="btn sm primary" onClick={() => onSave(Object.entries(bindings).filter(([, t]) => t.length > 0).map(([server, t]) => ({ server, tools: t })))}>
            Save
          </button>
        )
      }
    >
      <ErrorAlert error={servers.error} />
      {(servers.data || []).length === 0 && <div className="faint small">No server in this workspace yet.</div>}
      <div className="stack tight">
        {(servers.data || []).map((s) => {
          const chosen = bindings[s.id] || [];
          return (
            <div key={s.id} className="binding">
              <div className="row between">
                <strong>{s.name}</strong>
                <div className="row" style={{ gap: 6 }}>
                  {chosen.length > 0 && <Badge kind="info">{chosen.join(', ')}</Badge>}
                  {canWrite && (
                    <button className="btn sm ghost" onClick={() => setOpen(open === s.id ? null : s.id)}>
                      {open === s.id ? 'Done' : 'Pick the tools'}
                    </button>
                  )}
                </div>
              </div>
              {open === s.id && (
                <div style={{ marginTop: 8 }}>
                  {tools.loading && <Loading />}
                  {tools.data && (
                    <Checks
                      options={tools.data.tools.map((t) => ({ value: t.name, label: t.name }))}
                      value={chosen}
                      onChange={(v) => setBindings({ ...bindings, [s.id]: v })}
                    />
                  )}
                </div>
              )}
            </div>
          );
        })}
      </div>
    </Card>
  );
}

function AppEditor({ aid }) {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const confirm = useConfirm();
  const { navigate } = useRouter();
  const canWrite = can('config:write');
  const canCall = can('chat:use');
  const loaded = useAsync(() => backend.run('apps.get', workspace.id, { aid }), [workspace.id, aid]);
  const [draft, setDraft] = useState(null);
  const [file, setFile] = useState(null);
  const [tab, setTab] = useState('code');
  const [rendered, setRendered] = useState(null);
  const [renderError, setRenderError] = useState(null);
  const [source, setSource] = useState(null);
  const [live, setLive] = useState(null);
  const [running, setRunning] = useState(false);
  const [events, setEvents] = useState([]);
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    if (loaded.data) {
      setDraft(loaded.data);
      setFile((f) => (f && loaded.data.files[f] !== undefined ? f : loaded.data.entry));
    }
  }, [loaded.data]);

  // the preview follows the edits, rendered by the server the way the hosts get the app
  const renderKey = draft ? JSON.stringify({ files: draft.files, entry: draft.entry, csp: draft.csp, prefers_border: draft.prefers_border }) : null;
  useEffect(() => {
    if (!draft) return undefined;
    const timer = setTimeout(() => {
      backend
        .run('apps.render', workspace.id, { body: { app: { name: draft.name, uri: draft.uri, files: draft.files, entry: draft.entry, csp: draft.csp, prefers_border: draft.prefers_border } } })
        .then((r) => {
          setRendered(r);
          setRenderError(null);
          setEvents([]);
        })
        .catch(setRenderError);
    }, 500);
    return () => clearTimeout(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [renderKey]);

  if (!draft) {
    return <div className="content">{loaded.loading ? <Loading /> : <ErrorAlert error={loaded.error} />}</div>;
  }

  const saved = loaded.data;
  const dirty = JSON.stringify({ ...draft, bindings: null }) !== JSON.stringify({ ...saved, bindings: null });
  const set = (patch) => setDraft({ ...draft, ...patch });
  const sample = draft.sample || {};

  const save = (extra = {}) => {
    setSaving(true);
    const { id, bindings, file_names, size, ...form } = draft;
    return backend
      .run('apps.update', workspace.id, { aid, body: { ...form, ...extra } })
      .then((a) => {
        toast.success('App saved');
        loaded.reload();
        return a;
      })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };

  const remove = () =>
    confirm({ title: `Delete ${draft.name}?`, message: 'The tools showing it go back to text results.', danger: true, confirmLabel: 'Delete' }).then(
      (ok) =>
        ok &&
        backend
          .run('apps.delete', workspace.id, { aid })
          .then(() => navigate(`/workspaces/${workspace.id}/apps`))
          .catch(toast.error)
    );

  const rpc = (method, params) => {
    if (!source) return Promise.reject(new Error('pick a server tool as the source of the preview to call the server'));
    return backend.run('servers.rpc', workspace.id, { sid: source.server, body: { method, params } }).then((e) => (e.error ? Promise.reject(new Error(e.error.message)) : e.result));
  };

  const runTool = () => {
    setRunning(true);
    rpc('tools/call', { name: source.tool, arguments: sample.arguments || {} })
      .then((result) => setLive({ args: sample.arguments || {}, result, at: Date.now() }))
      .catch(toast.error)
      .finally(() => setRunning(false));
  };

  const shown = source && live ? live : { args: sample.arguments || {}, result: sample.result || { content: [] } };
  const csp = draft.csp || {};

  return (
    <div className="content wide app-editor">
      <PageHeader title={draft.name} description={<span className="mono">{draft.uri}</span>}>
        <Link className="btn" to={`/workspaces/${workspace.id}/apps`}>
          <Icon name="arrowLeft" />
          Apps
        </Link>
        {canWrite && (
          <>
            <button className="btn ghost" onClick={remove}>
              <Icon name="trash" />
            </button>
            <button className="btn primary" disabled={saving || !dirty} onClick={() => save()}>
              {saving ? 'Saving…' : dirty ? 'Save' : 'Saved'}
            </button>
          </>
        )}
      </PageHeader>
      <div className="app-split">
        <div className="stack app-left">
          <Tabs
            tabs={[
              { value: 'code', label: 'Code' },
              { value: 'sample', label: 'Sample call' },
              { value: 'settings', label: 'Settings' },
              { value: 'bridge', label: 'Bridge' },
            ]}
            value={tab}
            onChange={setTab}
          />
          {tab === 'code' && (
            <div className="card flush">
              <FilesBar
                files={draft.files}
                current={file}
                entry={draft.entry}
                canWrite={canWrite}
                onSelect={setFile}
                onAdd={(n) => {
                  set({ files: { ...draft.files, [n]: '' } });
                  setFile(n);
                }}
                onRemove={(n) => {
                  const { [n]: _, ...rest } = draft.files;
                  set({ files: rest });
                  if (file === n) setFile(draft.entry);
                }}
              />
              {file && draft.files[file] !== undefined && (
                <CodeArea key={file} value={draft.files[file]} language={languageOf(file)} readOnly={!canWrite} onChange={(v) => setDraft((d) => ({ ...d, files: { ...d.files, [file]: v } }))} />
              )}
            </div>
          )}
          {tab === 'sample' && (
            <Card title="Sample call" description="What the preview shows the app with: the arguments of a call of the tool, and its result (content, structuredContent).">
              <Field label="Arguments">
                <JsonInput key={`args-${aid}`} value={sample.arguments || {}} rows={6} onChange={(v) => set({ sample: { ...sample, arguments: v } })} />
              </Field>
              <Field label="Result">
                <JsonInput key={`result-${aid}`} value={sample.result || { content: [] }} rows={14} onChange={(v) => set({ sample: { ...sample, result: v } })} />
              </Field>
              {live && (
                <div className="row">
                  <button className="btn sm" onClick={() => set({ sample: { arguments: live.args, result: live.result } })}>
                    Keep the last real call as the sample
                  </button>
                </div>
              )}
            </Card>
          )}
          {tab === 'settings' && (
            <div className="stack">
              <Card title="App">
                <Field label="Name">
                  <TextInput value={draft.name} onChange={(name) => set({ name })} disabled={!canWrite} />
                </Field>
                <Field label="Description">
                  <TextInput value={draft.description} onChange={(description) => set({ description })} disabled={!canWrite} />
                </Field>
                <div className="grid cols-2">
                  <Field label="URI" hint="What the tools point at. Changing it changes every tool showing it.">
                    <TextInput className="mono" value={draft.uri} onChange={(uri) => set({ uri })} disabled={!canWrite} />
                  </Field>
                  <Field label="Entry" hint="The html file the app opens with.">
                    <Select value={draft.entry} onChange={(entry) => set({ entry })} options={Object.keys(draft.files).filter((n) => n.endsWith('.html')).map((n) => ({ value: n, label: n }))} disabled={!canWrite} />
                  </Field>
                </div>
                <div className="grid cols-2">
                  <Field label="Shown with a border" hint="A hint the host may follow.">
                    <Toggle value={draft.prefers_border !== false} onChange={(v) => set({ prefers_border: v })} disabled={!canWrite} />
                  </Field>
                  <Field label="ChatGPT (OpenAI Apps SDK)" hint="Also the openai/* keys ChatGPT reads: output template, widget CSP, description, domain, status texts.">
                    <Toggle value={draft.openai_compat} onChange={(openai_compat) => set({ openai_compat })} disabled={!canWrite} />
                  </Field>
                </div>
                {draft.openai_compat && (
                  <div className="grid cols-2">
                    <Field label="While the tool runs" hint="Shown by ChatGPT, 64 characters at most.">
                      <TextInput value={draft.invoking || ''} maxLength={64} onChange={(invoking) => set({ invoking: invoking || null })} placeholder="Looking up the forecast…" disabled={!canWrite} />
                    </Field>
                    <Field label="Once it ran" hint="64 characters at most.">
                      <TextInput value={draft.invoked || ''} maxLength={64} onChange={(invoked) => set({ invoked: invoked || null })} placeholder="Forecast ready" disabled={!canWrite} />
                    </Field>
                  </div>
                )}
              </Card>
              <Card title="Content security policy" description="What the app may reach beyond its own files. Hosts block anything else, and so does the preview.">
                <div className="grid cols-2">
                  <Field label="APIs it calls (connect)" hint="One origin per line: https://api.example.com">
                    <LinesInput rows={3} value={csp.connect_domains || []} onChange={(v) => set({ csp: { ...csp, connect_domains: v } })} disabled={!canWrite} />
                  </Field>
                  <Field label="Scripts, styles, images, fonts" hint="https://cdn.jsdelivr.net, https://*.example.com">
                    <LinesInput rows={3} value={csp.resource_domains || []} onChange={(v) => set({ csp: { ...csp, resource_domains: v } })} disabled={!canWrite} />
                  </Field>
                  <Field label="Frames">
                    <LinesInput rows={2} value={csp.frame_domains || []} onChange={(v) => set({ csp: { ...csp, frame_domains: v } })} disabled={!canWrite} />
                  </Field>
                  {draft.openai_compat && (
                    <Field label="Links it opens (ChatGPT)" hint="Where window.openai.openExternal may send the user.">
                      <LinesInput rows={2} value={csp.redirect_domains || []} onChange={(v) => set({ csp: { ...csp, redirect_domains: v } })} disabled={!canWrite} />
                    </Field>
                  )}
                  <Field label="Sandbox domain" hint="The origin hosts serve the app from. Required to publish it in the ChatGPT app directory, one per app.">
                    <TextInput value={draft.domain || ''} onChange={(domain) => set({ domain: domain || null })} disabled={!canWrite} />
                  </Field>
                </div>
              </Card>
              <BindingsCard
                key={JSON.stringify(saved.bindings)}
                app={saved}
                canWrite={canWrite}
                onSave={(bindings) => backend.run('apps.update', workspace.id, { aid, body: { bindings } }).then(() => {
                  toast.success('Bindings saved');
                  loaded.reload();
                }).catch(toast.error)}
              />
            </div>
          )}
          {tab === 'bridge' && (
            <Card title="The bridge" description={<>Every app gets it with <span className="mono">{'<script src="mcp-app-bridge.js"></script>'}</span>: it speaks the MCP Apps protocol with the host and applies its theme.</>}>
              <table className="table compact">
                <tbody>
                  {BRIDGE_API.map(([sig, what]) => (
                    <tr key={sig}>
                      <td className="mono small">{sig}</td>
                      <td className="muted small">{what}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </Card>
          )}
        </div>
        <div className="stack app-right">
          <div className="row between">
            <span className="label-small">Preview</span>
            {canCall && <PreviewSource app={saved} source={source} onChange={(s) => { setSource(s); setLive(null); }} onRun={runTool} running={running} />}
          </div>
          <ErrorAlert error={renderError} />
          {rendered && (
            <AppHost
              key={rendered.html}
              html={rendered.html}
              meta={rendered.meta}
              title={draft.name}
              tool={source ? { name: source.tool } : { name: 'sample' }}
              toolInput={shown.args}
              toolResult={shown.result}
              callTool={(name, args) => rpc('tools/call', { name, arguments: args })}
              readResource={(uri) => rpc('resources/read', { uri })}
              onMessage={(params) => {
                const text = ((params && params.content) || []).map((c) => c.text).filter(Boolean).join('\n');
                toast.success(`The app says to the conversation: ${text}`);
                return Promise.resolve({});
              }}
              onEvent={(e) => setEvents((list) => [...list.slice(-199), e])}
            />
          )}
          {source && !live && <div className="faint small">Call the tool to preview the app with its real result.</div>}
          <details className="app-events">
            <summary>
              Messages between the app and the host <span className="faint">({events.length})</span>
            </summary>
            <div className="stack tight">
              {events.length === 0 && <div className="faint small">None yet.</div>}
              {events.map((e, i) => (
                <div key={i} className={`app-event ${e.dir}`}>
                  <span className="mono small">{e.dir === 'app' ? 'app → host' : 'host → app'}</span>
                  <span className="mono small strong">{e.message.method || (e.message.error ? 'error' : 'result')}</span>
                  <JsonBlock value={e.message} maxHeight={160} />
                </div>
              ))}
            </div>
          </details>
        </div>
      </div>
    </div>
  );
}
