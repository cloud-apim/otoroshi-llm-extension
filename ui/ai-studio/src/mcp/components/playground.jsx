import { useEffect, useMemo, useState } from 'react';
import { Badge, Empty, ErrorAlert, Field, Loading, Select, Tabs, useAsync, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';
import { SchemaForm } from './schemaform';
import { JsonBlock, ToolResult } from './toolresult';
import { ToolApp } from './apphost';

// the last arguments a tool was called with from this browser, to call it again as it was
const argsKey = (server, tool) => `mcp-studio:args:${server}:${tool}`;
function rememberedArgs(server, tool) {
  try {
    return JSON.parse(window.localStorage.getItem(argsKey(server, tool)) || 'null');
  } catch (e) {
    return null;
  }
}
function rememberArgs(server, tool, args) {
  try {
    window.localStorage.setItem(argsKey(server, tool), JSON.stringify(args || {}));
  } catch (e) {}
}

// the app a tool shows its result in, when it has one (MCP Apps)
export const appOf = (tool) => (tool && tool._meta && tool._meta.ui && tool._meta.ui.resourceUri) || (tool && tool._meta && tool._meta['openai/outputTemplate']) || null;

/**
 * Who the playground calls the server as: the studio (every scope of the server, no api key), or one of the api keys
 * of the workspace, whose scopes, rules and rate limits then apply.
 */
export function TestAs({ workspace, value, onChange }) {
  const keys = useAsync(() => backend.run('keys.list', workspace.id), [workspace.id]);
  const options = [{ value: '', label: 'The studio (every tool, every scope)' }, ...(keys.data || []).map((k) => ({ value: k.client_id, label: `API key: ${k.name}` }))];
  return (
    <Field label="Call as" hint="An API key gets exactly what a client using it would: its scopes, rules and rate limits.">
      <Select value={value || ''} onChange={(v) => onChange(v || null)} options={options} />
    </Field>
  );
}

function ToolList({ tools, selected, onSelect }) {
  const [q, setQ] = useState('');
  const shown = tools.filter((t) => !q || `${t.name} ${t.title || ''} ${t.description || ''}`.toLowerCase().includes(q.toLowerCase()));
  return (
    <div className="tool-list">
      <input className="input" placeholder={`Search ${tools.length} tools`} value={q} onChange={(e) => setQ(e.target.value)} />
      {shown.map((t) => (
        <button key={t.name} className={`tool-item ${selected === t.name ? 'active' : ''}`} onClick={() => onSelect(t.name)}>
          <span className="mono truncate">{t.name}</span>
          {appOf(t) && (
            <Badge kind="info" title={`Shows its result in ${appOf(t)}`}>
              App
            </Badge>
          )}
        </button>
      ))}
      {shown.length === 0 && <div className="faint small">No tool</div>}
    </div>
  );
}

/**
 * The playground of a server: what a client sees of it (its tools, resources and prompts), and calls to them made
 * for real, through the studio admin api, which serves them with the virtual server of the server. `renderApp`
 * shows the app of a tool after a call (MCP Apps).
 */
export function Playground({ workspace, server, renderApp }) {
  const [as, setAs] = useState(null);
  const [tab, setTab] = useState('tools');
  const [selected, setSelected] = useState(null);
  const [calls, setCalls] = useState({});
  const [busy, setBusy] = useState(false);
  const [seed, setSeed] = useState({ key: 0, values: {} });
  const preview = useAsync(() => backend.run('servers.preview', workspace.id, { sid: server.id, body: { as: as ? { apikey: as } : {} } }), [workspace.id, server.id, as]);
  const tools = (preview.data && preview.data.tools) || [];
  const tool = tools.find((t) => t.name === selected) || null;

  useEffect(() => {
    if (!selected && tools.length > 0) setSelected(tools[0].name);
  }, [tools, selected]);

  const rpc = (method, params) =>
    backend.run('servers.rpc', workspace.id, { sid: server.id, body: { method, params, as: as ? { apikey: as } : {} } });

  const callTool = (args) => {
    rememberArgs(server.id, tool.name, args);
    setBusy(true);
    rpc('tools/call', { name: tool.name, arguments: args })
      .then((envelope) => setCalls((c) => ({ ...c, [tool.name]: { envelope, args, at: Date.now() } })))
      .catch((e) => setCalls((c) => ({ ...c, [tool.name]: { envelope: { error: { code: e.status || 0, message: e.message } }, args, at: Date.now() } })))
      .finally(() => setBusy(false));
  };

  const last = tool ? calls[tool.name] : null;

  return (
    <div className="stack">
      <div className="row top" style={{ gap: 20 }}>
        <div style={{ minWidth: 320 }}>
          <TestAs workspace={workspace} value={as} onChange={setAs} />
        </div>
        <div className="grow">
          <Tabs
            tabs={[
              { value: 'tools', label: `Tools (${tools.length})` },
              { value: 'resources', label: `Resources (${preview.data ? preview.data.resources.length + preview.data.resource_templates.length : 0})` },
              { value: 'prompts', label: `Prompts (${preview.data ? preview.data.prompts.length : 0})` },
            ]}
            value={tab}
            onChange={setTab}
          />
        </div>
      </div>
      {preview.loading && !preview.data && <Loading />}
      <ErrorAlert error={preview.error} />
      {preview.data && Object.keys(preview.data.errors || {}).length > 0 && (
        <div className="alert warning">
          {Object.entries(preview.data.errors).map(([k, v]) => (
            <div key={k}>
              {k}: {v}
            </div>
          ))}
        </div>
      )}
      {preview.data && preview.data.collisions.length > 0 && (
        <div className="alert warning">
          Served twice, only the first one is ever called: <span className="mono">{preview.data.collisions.join(', ')}</span>. Give a prefix to one of the sources.
        </div>
      )}
      {preview.data && tab === 'tools' && (
        tools.length === 0 ? (
          <div className="card">
            <Empty title="No tool">Add sources or functions to the server, in its Tools tab.</Empty>
          </div>
        ) : (
          <div className="playground">
            <ToolList tools={tools} selected={selected} onSelect={setSelected} />
            {tool && (
              <div className="stack playground-main">
                <div className="card stack">
                  <div>
                    <h3 className="mono">{tool.name}</h3>
                    {tool.title && <div className="muted">{tool.title}</div>}
                    {tool.description && <p className="muted">{tool.description}</p>}
                    {tool.annotations && (
                      <div className="row" style={{ gap: 6, flexWrap: 'wrap' }}>
                        {tool.annotations.readOnlyHint && <Badge>read only</Badge>}
                        {tool.annotations.destructiveHint && <Badge kind="negative">destructive</Badge>}
                        {tool.annotations.idempotentHint && <Badge>idempotent</Badge>}
                        {tool.annotations.openWorldHint && <Badge>open world</Badge>}
                      </div>
                    )}
                  </div>
                  <SchemaForm
                    schema={tool.inputSchema}
                    busy={busy}
                    onSubmit={callTool}
                    seed={seed.key ? seed.values : rememberedArgs(server.id, tool.name) || {}}
                    seedKey={`${tool.name}-${seed.key}`}
                  />
                </div>
                {last && (
                  <div className="card stack">
                    <ToolResult envelope={last.envelope} />
                    {renderApp && appOf(tool) && last.envelope && last.envelope.result && !last.envelope.result.isError &&
                      renderApp({
                        tool,
                        args: last.args,
                        result: last.envelope.result,
                        key: last.at,
                        callTool: (name, args) => rpc('tools/call', { name, arguments: args }).then((e) => e.result || Promise.reject(new Error((e.error && e.error.message) || 'call failed'))),
                        readResource: (uri) => rpc('resources/read', { uri }).then((e) => e.result || Promise.reject(new Error((e.error && e.error.message) || 'read failed'))),
                        onReinject: (values) => setSeed({ key: Date.now(), values }),
                      })}
                  </div>
                )}
              </div>
            )}
          </div>
        )
      )}
      {preview.data && tab === 'resources' && <ResourcesTab preview={preview.data} rpc={rpc} />}
      {preview.data && tab === 'prompts' && <PromptsTab preview={preview.data} rpc={rpc} />}
    </div>
  );
}

// the playground of a server, the apps of its tools shown after a call: what the app says is shown as a message
export function ServerPlayground({ workspace, server }) {
  const toast = useToast();
  return (
    <Playground
      workspace={workspace}
      server={server}
      renderApp={(p) => (
        <div className="stack tight" key={p.key}>
          <span className="label-small">App · {appOf(p.tool)}</span>
          <ToolApp
            uri={appOf(p.tool)}
            tool={p.tool}
            args={p.args}
            result={p.result}
            callTool={p.callTool}
            readResource={p.readResource}
            onMessage={(params) => {
              const text = ((params && params.content) || []).map((c) => c.text).filter(Boolean).join('\n');
              toast.success(`The app says to the conversation: ${text}`);
              return Promise.resolve({});
            }}
          />
        </div>
      )}
    />
  );
}

function ResourcesTab({ preview, rpc }) {
  const [read, setRead] = useState(null);
  const all = [...preview.resources];
  if (all.length === 0 && preview.resource_templates.length === 0) {
    return (
      <div className="card">
        <Empty title="No resource">Resources are documents a server gives its clients: the apps of its tools, files, references.</Empty>
      </div>
    );
  }
  return (
    <div className="stack">
      <div className="card">
        <table className="table">
          <thead>
            <tr>
              <th>URI</th>
              <th>Name</th>
              <th>Type</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {all.map((r) => (
              <tr key={r.uri}>
                <td className="mono">{r.uri}</td>
                <td>{r.title || r.name}</td>
                <td className="mono small">{r.mimeType || ''}</td>
                <td>
                  <button className="btn sm" onClick={() => rpc('resources/read', { uri: r.uri }).then((e) => setRead({ uri: r.uri, envelope: e }))}>
                    Read
                  </button>
                </td>
              </tr>
            ))}
            {preview.resource_templates.map((t) => (
              <tr key={t.uriTemplate}>
                <td className="mono">{t.uriTemplate}</td>
                <td>{t.title || t.name}</td>
                <td className="mono small">{t.mimeType || 'template'}</td>
                <td />
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {read && (
        <div className="card stack">
          <h3 className="mono">{read.uri}</h3>
          <JsonBlock value={read.envelope.result || read.envelope.error} />
        </div>
      )}
    </div>
  );
}

function PromptsTab({ preview, rpc }) {
  const [selected, setSelected] = useState(null);
  const [args, setArgs] = useState({});
  const [result, setResult] = useState(null);
  const prompt = preview.prompts.find((p) => p.name === selected);
  const options = useMemo(() => preview.prompts.map((p) => ({ value: p.name, label: p.title || p.name })), [preview.prompts]);
  if (preview.prompts.length === 0) {
    return (
      <div className="card">
        <Empty title="No prompt">Prompts are ready-made messages a server offers its users.</Empty>
      </div>
    );
  }
  return (
    <div className="card stack">
      <Field label="Prompt">
        <Select value={selected || ''} onChange={setSelected} options={options} placeholder="Pick a prompt" />
      </Field>
      {prompt && (
        <>
          {prompt.description && <p className="muted">{prompt.description}</p>}
          {(prompt.arguments || []).map((a) => (
            <Field key={a.name} label={a.name} hint={a.description}>
              <input className="input" value={args[a.name] || ''} onChange={(e) => setArgs({ ...args, [a.name]: e.target.value })} />
            </Field>
          ))}
          <div className="row">
            <button className="btn primary" onClick={() => rpc('prompts/get', { name: prompt.name, arguments: args }).then(setResult)}>
              <Icon name="play" />
              Get the prompt
            </button>
          </div>
          {result && <JsonBlock value={result.result || result.error} />}
        </>
      )}
    </div>
  );
}
