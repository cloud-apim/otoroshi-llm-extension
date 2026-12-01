import { useEffect, useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Card, Empty, ErrorAlert, Field, Loading, PageHeader, Segmented, Select, TextArea, TextInput, Toggle, useAsync, useConfirm, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';
import { Link, useRouter } from '../../lib/router';
import { JsonBlock } from '../components/toolresult';
import { SchemaForm } from '../components/schemaform';
import { CodeArea } from '../components/codearea';

const KINDS = [
  { value: 'http', label: 'HTTP call' },
  { value: 'route', label: 'Otoroshi route' },
  { value: 'js', label: 'JavaScript' },
  { value: 'workflow', label: 'Workflow' },
];

const TYPES = ['string', 'number', 'integer', 'boolean', 'array', 'object'];

const DEFAULT_JS = `exports.tool_call = function(args_str) {
  const args = JSON.parse(args_str);
  // what the tool answers: a string, or JSON.stringify of an object for a structured answer
  return JSON.stringify({ hello: args.name || 'world' });
};`;

// the parameters of a function as rows (name, type, description, required) rather than a json schema
function toRows(fn) {
  const required = fn.required || [];
  return Object.entries(fn.parameters || {}).map(([name, p]) => ({ name, type: p.type || 'string', description: p.description || '', required: required.includes(name), enum: (p.enum || []).join(', ') }));
}

function fromRows(rows) {
  const parameters = {};
  rows.filter((r) => r.name.trim()).forEach((r) => {
    const p = { type: r.type };
    if (r.description.trim()) p.description = r.description.trim();
    const values = r.enum.split(',').map((v) => v.trim()).filter(Boolean);
    if (values.length && r.type === 'string') p.enum = values;
    if (r.type === 'array') p.items = { type: 'string' };
    parameters[r.name.trim()] = p;
  });
  return { parameters, required: rows.filter((r) => r.name.trim() && r.required).map((r) => r.name.trim()) };
}

function ParametersEditor({ rows, onChange }) {
  const set = (idx, patch) => onChange(rows.map((r, i) => (i === idx ? { ...r, ...patch } : r)));
  return (
    <div className="stack tight">
      <table className="table compact">
        <thead>
          <tr>
            <th>Name</th>
            <th>Type</th>
            <th>Description (what the model reads)</th>
            <th>Values</th>
            <th>Required</th>
            <th />
          </tr>
        </thead>
        <tbody>
          {rows.map((r, idx) => (
            <tr key={idx}>
              <td>
                <input className="input mono small" value={r.name} onChange={(e) => set(idx, { name: e.target.value })} placeholder="city" />
              </td>
              <td>
                <select className="input small" value={r.type} onChange={(e) => set(idx, { type: e.target.value })}>
                  {TYPES.map((t) => (
                    <option key={t} value={t}>
                      {t}
                    </option>
                  ))}
                </select>
              </td>
              <td>
                <input className="input small" value={r.description} onChange={(e) => set(idx, { description: e.target.value })} placeholder="The city, as written by the user" />
              </td>
              <td>
                <input className="input small" value={r.enum} disabled={r.type !== 'string'} onChange={(e) => set(idx, { enum: e.target.value })} placeholder="a, b, c" />
              </td>
              <td>
                <input type="checkbox" checked={r.required} onChange={(e) => set(idx, { required: e.target.checked })} />
              </td>
              <td>
                <button className="btn sm ghost" onClick={() => onChange(rows.filter((_, i) => i !== idx))}>
                  <Icon name="x" />
                </button>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      <div className="row">
        <button className="btn sm" onClick={() => onChange([...rows, { name: '', type: 'string', description: '', required: true, enum: '' }])}>
          <Icon name="plus" />
          Add a parameter
        </button>
      </div>
    </div>
  );
}

function HeadersText({ value, onChange }) {
  const [text, setText] = useState(() => Object.entries(value || {}).map(([k, v]) => `${k}: ${v}`).join('\n'));
  return (
    <textarea
      className="mono"
      rows={2}
      value={text}
      placeholder={'Authorization: Bearer ${vault://local/api-token}'}
      onChange={(e) => {
        setText(e.target.value);
        const headers = {};
        e.target.value.split('\n').forEach((line) => {
          const i = line.indexOf(':');
          if (i > 0) headers[line.substring(0, i).trim()] = line.substring(i + 1).trim();
        });
        onChange(headers);
      }}
    />
  );
}

function HttpFields({ value, onChange, route, routes }) {
  const set = (patch) => onChange({ ...value, ...patch });
  return (
    <div className="stack">
      {route && (
        <Field label="Route" hint="Called through the gateway: its plugins, quotas and analytics apply.">
          <Select value={value.route_id || ''} onChange={(route_id) => set({ route_id })} options={(routes || []).map((r) => ({ value: r.id, label: `${r.name} (${(r.domains || [])[0] || ''})` }))} placeholder="Pick a route" />
        </Field>
      )}
      <div className="row top" style={{ gap: 10 }}>
        <div style={{ width: 120 }}>
          <Field label="Method">
            <Select value={value.method || 'GET'} onChange={(method) => set({ method })} options={['GET', 'POST', 'PUT', 'PATCH', 'DELETE'].map((m) => ({ value: m, label: m }))} />
          </Field>
        </div>
        <div className="grow">
          {route ? (
            <Field label="Path" hint="After the path of the route. ${name} is replaced by the argument of that name.">
              <TextInput value={value.path || ''} onChange={(path) => set({ path })} placeholder="/flights/${flight}" />
            </Field>
          ) : (
            <Field label="URL" hint="${name} is replaced by the argument of that name.">
              <TextInput value={value.url || ''} onChange={(url) => set({ url })} placeholder="https://api.example.com/weather?city=${city}" />
            </Field>
          )}
        </div>
      </div>
      <Field label="Headers">
        <HeadersText value={value.headers} onChange={(headers) => set({ headers })} />
      </Field>
      {(value.method || 'GET') !== 'GET' && (
        <Field label="Body" hint="${name} placeholders accepted.">
          <TextArea className="mono" rows={4} value={typeof value.body === 'string' ? value.body : value.body ? JSON.stringify(value.body, null, 2) : ''} onChange={(body) => set({ body })} placeholder={'{ "city": "${city}" }'} />
        </Field>
      )}
      <Field label="Keep only" hint="A path in the json response (e.g. data.items), for an answer the model reads easily. Empty: the whole response.">
        <TextInput value={value.response_path || ''} onChange={(response_path) => set({ response_path })} placeholder="data" />
      </Field>
    </div>
  );
}

// what a client is told of the effects of a tool: the ChatGPT app directory wants the first three on every tool
const HINTS = [
  { key: 'readOnlyHint', label: 'Read only', hint: 'It only reads or computes: nothing changes.' },
  { key: 'destructiveHint', label: 'Destructive', hint: 'It deletes, overwrites, cancels, revokes or sends something for good.' },
  { key: 'openWorldHint', label: 'Open world', hint: 'It reaches public or open-ended things (the web, any address), not only your own data.' },
  { key: 'idempotentHint', label: 'Idempotent', hint: 'Calling it twice with the same arguments does nothing more.' },
];

const schemaOf = (rows) => {
  const { parameters, required } = fromRows(rows);
  return { type: 'object', properties: parameters, required };
};

function FunctionEditor({ fid }) {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const confirm = useConfirm();
  const { navigate } = useRouter();
  const isNew = fid === 'new';
  const canWrite = can('config:write');
  const loaded = useAsync(() => (isNew ? Promise.resolve(null) : backend.run('functions.get', workspace.id, { fid })), [workspace.id, fid]);
  const [form, setForm] = useState(null);
  const [result, setResult] = useState(null);
  const [saving, setSaving] = useState(false);
  const kind = form ? form.kind : 'http';
  const routes = useAsync(() => (kind === 'route' ? backend.run('functions.routes', workspace.id) : Promise.resolve([])), [workspace.id, kind]);
  const apps = useAsync(() => backend.run('apps.list', workspace.id), [workspace.id]);
  const workflows = useAsync(() => (kind === 'workflow' ? backend.run('functions.workflows', workspace.id) : Promise.resolve([])), [workspace.id, kind]);

  useEffect(() => {
    if (isNew) {
      setForm({
        name: '',
        description: '',
        kind: 'http',
        rows: [],
        http: { method: 'GET', url: '', headers: {} },
        route: { method: 'GET', path: '', headers: {} },
        code: DEFAULT_JS,
        workflowId: '',
        annotations: { readOnlyHint: true, destructiveHint: false, openWorldHint: false, idempotentHint: true },
        outputSchema: '',
        app: '',
      });
    } else if (loaded.data) {
      const fn = loaded.data;
      setForm({
        name: fn.name,
        description: fn.description,
        kind: fn.kind,
        rows: toRows(fn),
        http: fn.kind === 'http' ? fn.http : { method: 'GET', url: '', headers: {} },
        route: fn.kind === 'route' ? fn.route : { method: 'GET', path: '', headers: {} },
        code: fn.kind === 'js' ? fn.js.code : DEFAULT_JS,
        workflowId: fn.kind === 'workflow' ? fn.workflow.workflow_id || '' : '',
        annotations: { ...(fn.annotations || {}) },
        outputSchema: fn.output_schema ? JSON.stringify(fn.output_schema, null, 2) : '',
        app: fn.app || '',
      });
    }
  }, [isNew, loaded.data]);

  if (!form) {
    return <div className="content">{loaded.loading || isNew ? <Loading /> : <ErrorAlert error={loaded.error} />}</div>;
  }

  const set = (patch) => setForm({ ...form, ...patch });
  let outputSchema = null;
  let outputSchemaError = null;
  if (form.outputSchema.trim()) {
    try {
      outputSchema = JSON.parse(form.outputSchema);
    } catch (e) {
      outputSchemaError = 'not valid json';
    }
  }
  const missingHints = HINTS.slice(0, 3).filter((h) => typeof form.annotations[h.key] !== 'boolean');

  const body = () => ({
    name: form.name,
    description: form.description,
    kind: form.kind,
    ...fromRows(form.rows),
    // every hint said, true or false: what the hosts and the ChatGPT app directory read
    annotations: Object.fromEntries(HINTS.map((h) => [h.key, !!form.annotations[h.key]])),
    output_schema: outputSchema,
    app: form.app || null,
    http: form.kind === 'http' ? form.http : undefined,
    route: form.kind === 'route' ? form.route : undefined,
    js: form.kind === 'js' ? { code: form.code } : undefined,
    workflow: form.kind === 'workflow' ? { workflow_id: form.workflowId } : undefined,
  });

  const test = (args) => {
    setResult({ loading: true });
    backend
      .run('functions.test', workspace.id, { body: { id: isNew ? undefined : fid, function: body(), arguments: args } })
      .then(setResult)
      .catch((e) => setResult({ error: e.message }));
  };

  const save = () => {
    if (outputSchemaError) return toast.error('The output schema is not valid json');
    setSaving(true);
    const op = isNew ? backend.run('functions.create', workspace.id, { body: body() }) : backend.run('functions.update', workspace.id, { fid, body: body() });
    op.then((saved) => {
      toast.success('Function saved');
      if (isNew) navigate(`/workspaces/${workspace.id}/functions/${saved.id}`, { replace: true });
      else loaded.reload();
    })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };

  const remove = () =>
    confirm({
      title: `Delete ${form.name}?`,
      message: loaded.data && loaded.data.used_by.length ? `${loaded.data.used_by.length} server(s) serve it: they stop serving it.` : 'No server serves it.',
      danger: true,
      confirmLabel: 'Delete',
    }).then((ok) => ok && backend.run('functions.delete', workspace.id, { fid }).then(() => navigate(`/workspaces/${workspace.id}/functions`)).catch(toast.error));

  return (
    <div className="content wide">
      <PageHeader title={isNew ? 'New function' : form.name} description={isNew ? 'A tool you write yourself.' : (KINDS.find((k) => k.value === form.kind) || {}).label}>
        <Link className="btn" to={`/workspaces/${workspace.id}/functions`}>
          <Icon name="arrowLeft" />
          Functions
        </Link>
        {canWrite && !isNew && (
          <button className="btn ghost" onClick={remove} title="Delete">
            <Icon name="trash" />
          </button>
        )}
        {canWrite && (
          <button className="btn primary" disabled={!form.name.trim() || saving} onClick={save}>
            {saving ? 'Saving…' : isNew ? 'Create' : 'Save'}
          </button>
        )}
      </PageHeader>
      <div className="app-split">
        <fieldset className="bare stack" disabled={!canWrite}>
          <Card title="Tool">
            <div className="grid cols-2">
              <Field label="Name" hint="What clients and models call it: letters, digits, _ - . (a verb first: get_weather).">
                <TextInput className="mono" value={form.name} onChange={(name) => set({ name })} placeholder="get_weather" autoFocus={isNew} />
              </Field>
              <Field label="Kind">
                <Segmented options={KINDS} value={form.kind} onChange={(k) => set({ kind: k })} />
              </Field>
            </div>
            <Field label="Description" hint="What the model reads to decide when to call it: what it does, when it is the right tool, its limits and its effects.">
              <TextArea value={form.description} onChange={(description) => set({ description })} rows={3} placeholder="Gives the current weather of a city. Use it when the user asks about the weather, rain or temperature." />
            </Field>
          </Card>
          <Card title="Parameters" description="What the model gives the tool. Each one becomes a ${name} placeholder.">
            <ParametersEditor rows={form.rows} onChange={(rows) => set({ rows })} />
          </Card>
          <Card title={(KINDS.find((k) => k.value === form.kind) || {}).label}>
            {form.kind === 'http' && <HttpFields value={form.http} onChange={(http) => set({ http })} />}
            {form.kind === 'route' && <HttpFields value={form.route} onChange={(route) => set({ route })} route routes={routes.data} />}
            {form.kind === 'js' && (
              <Field label="Code" hint="Runs in a sandbox (QuickJS in WebAssembly). tool_call gets the arguments as a json string.">
                <div className="card flush">
                  <CodeArea value={form.code} onChange={(code) => setForm((f) => ({ ...f, code }))} readOnly={!canWrite} height={380} language="javascript" />
                </div>
              </Field>
            )}
            {form.kind === 'workflow' && (
              <Field label="Workflow" hint="An Otoroshi workflow: the arguments are its input, what it returns is the answer.">
                <Select
                  value={form.workflowId}
                  onChange={(workflowId) => set({ workflowId })}
                  placeholder={workflows.loading ? 'Loading the workflows…' : 'Pick a workflow'}
                  options={[
                    ...(workflows.data || []).map((w) => ({ value: w.id, label: w.name })),
                    // a workflow the caller can not read any more stays the one of the function
                    ...(form.workflowId && !(workflows.data || []).some((w) => w.id === form.workflowId) && !workflows.loading ? [{ value: form.workflowId, label: form.workflowId }] : []),
                  ]}
                />
                {workflows.data && workflows.data.length === 0 && <div className="faint small">No workflow you can read yet: make one in the Otoroshi console (Workflows).</div>}
              </Field>
            )}
          </Card>
          <Card title="Effects" description="What hosts are told before they call it: Claude and ChatGPT ask the user first for a tool that changes things.">
            <div className="grid cols-2">
              {HINTS.map((h) => (
                <Field key={h.key} label={h.label} hint={h.hint}>
                  <Toggle value={!!form.annotations[h.key]} onChange={(v) => set({ annotations: { ...form.annotations, [h.key]: v } })} />
                </Field>
              ))}
            </div>
            {missingHints.length > 0 && !isNew && <div className="faint small">Saved, every hint is said explicitly: the ChatGPT app directory requires it.</div>}
          </Card>
          <Card title="App" description="The interface its result shows in, in Claude, ChatGPT and the other hosts of MCP Apps: every server serving the function serves the app too.">
            <div className="row" style={{ gap: 10 }}>
              <div className="grow">
                <Select
                  value={form.app}
                  onChange={(app) => set({ app })}
                  options={[{ value: '', label: 'No app: the result shows as text' }, ...(apps.data || []).map((a) => ({ value: a.id, label: `${a.name} (${a.uri})` }))]}
                />
              </div>
              {form.app && (
                <Link className="btn sm" to={`/workspaces/${workspace.id}/apps/${form.app}`}>
                  Open the app
                </Link>
              )}
            </div>
            {(apps.data || []).length === 0 && <div className="faint small">No app in the workspace yet: make one in Apps.</div>}
          </Card>
          <Card title="Output schema" description="The shape of its structured answer. The ChatGPT app directory wants one on every tool that answers structured content.">
            <div className="card flush">
              <CodeArea value={form.outputSchema} onChange={(o) => setForm((f) => ({ ...f, outputSchema: o }))} readOnly={!canWrite} height={200} language="json" />
            </div>
            {!form.outputSchema.trim() && <div className="faint small">Empty: no output schema. For example {'{ "type": "object", "properties": { "temperature": { "type": "number" } } }'}</div>}
            {outputSchemaError && <div className="error">{outputSchemaError}</div>}
          </Card>
        </fieldset>
        <div className="stack app-right">
          <Card title="Try it" description="Called for real, as a server would call it, with what is in the form (saved or not).">
            <SchemaForm schema={schemaOf(form.rows)} busy={result && result.loading} onSubmit={test} seedKey={JSON.stringify(form.rows.map((r) => r.name))} submitLabel="Call it" />
          </Card>
          {result && result.error && <div className="alert error">{result.error}</div>}
          {result && result.text !== undefined && (
            <Card>
              <div className="stack tight">
                <div className="row">
                  {result.is_error ? <Badge kind="negative">error</Badge> : <Badge kind="positive">ok</Badge>}
                  {result.status && <span className="faint small">HTTP {result.status}</span>}
                  <span className="faint small">{result.duration_ms} ms</span>
                </div>
                <JsonBlock value={result.structured || result.text} />
              </div>
            </Card>
          )}
        </div>
      </div>
    </div>
  );
}

export function FunctionsPage({ sub }) {
  if (sub) return <FunctionEditor key={sub} fid={sub} />;
  return <FunctionsList />;
}

function FunctionsList() {
  const { workspace } = useWorkspace();
  const can = useCan();
  const { navigate } = useRouter();
  const fns = useAsync(() => backend.run('functions.list', workspace.id), [workspace.id]);
  const list = fns.data || [];
  const open = (id) => navigate(`/workspaces/${workspace.id}/functions/${id}`);
  return (
    <div className="content">
      <PageHeader title="Functions" description="Tools you write yourself: an HTTP call, a route of the gateway, a JavaScript function or a workflow.">
        {can('config:write') && (
          <button className="btn primary" onClick={() => open('new')}>
            <Icon name="plus" />
            New function
          </button>
        )}
      </PageHeader>
      <ErrorAlert error={fns.error} />
      {fns.loading && !fns.data && <Loading />}
      {fns.data && list.length === 0 && (
        <div className="card">
          <Empty title="No function yet">Describe an HTTP call of your API as a tool, in a form: its parameters, its URL, what to keep of its response.</Empty>
        </div>
      )}
      {list.length > 0 && (
        <div className="card">
          <table className="table">
            <thead>
              <tr>
                <th>Tool</th>
                <th>Kind</th>
                <th>Description</th>
                <th>Effects</th>
                <th>Servers</th>
              </tr>
            </thead>
            <tbody>
              {list.map((f) => (
                <tr key={f.id} className="clickable" onClick={() => open(f.id)}>
                  <td className="mono">
                    {f.name} {f.version && <Badge title="A copy made for this version of a published server">{f.version}</Badge>}
                  </td>
                  <td>
                    <Badge>{(KINDS.find((k) => k.value === f.kind) || {}).label || f.kind}</Badge>
                  </td>
                  <td className="muted small truncate" style={{ maxWidth: 380 }}>
                    {f.description}
                  </td>
                  <td>
                    {f.annotations && f.annotations.readOnlyHint && <Badge>read only</Badge>}
                    {f.annotations && f.annotations.destructiveHint && <Badge kind="negative">destructive</Badge>}
                    {(!f.annotations || HINTS.slice(0, 3).some((h) => typeof f.annotations[h.key] !== 'boolean')) && (
                      <Badge kind="warning" title="Not every effect is said: the ChatGPT app directory requires them">to say</Badge>
                    )}
                  </td>
                  <td>{f.used_by.length}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
