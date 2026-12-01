import { useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Empty, ErrorAlert, Field, Loading, Modal, NumberInput, PageHeader, Segmented, Select, TextInput, Toggle, useAsync, useConfirm, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';

export const TRANSPORTS = [
  { value: 'http_2026_07_28', label: 'Streamable HTTP, stateless (2026-07-28)' },
  { value: 'http', label: 'Streamable HTTP (2025-11-25)' },
  { value: 'sse', label: 'SSE (legacy)' },
  { value: 'ws', label: 'WebSocket' },
];

export const emptySource = (kind = 'mcp') => ({ kind, name: '', description: '', url: '', transport: 'http', headers: {}, timeout: 30000, forward_auth: false, forward_client_hints: true, openapi: {} });

// the headers of a source, one `Name: value` per line
function HeadersInput({ value, onChange }) {
  const [text, setText] = useState(() =>
    Object.entries(value || {})
      .map(([k, v]) => `${k}: ${v}`)
      .join('\n')
  );
  return (
    <textarea
      className="mono"
      rows={3}
      value={text}
      placeholder={'Authorization: Bearer ${vault://local/github-token}'}
      onChange={(e) => {
        setText(e.target.value);
        const headers = {};
        e.target.value.split('\n').forEach((line) => {
          const idx = line.indexOf(':');
          if (idx > 0) headers[line.substring(0, idx).trim()] = line.substring(idx + 1).trim();
        });
        onChange(headers);
      }}
    />
  );
}

/** the fields of a source: an MCP server by its url and transport, or an OpenAPI spec */
export function SourceFields({ value, onChange, kinds = ['mcp', 'openapi'], urlLabel = 'URL', urlHint = 'The MCP endpoint of the server.' }) {
  const set = (patch) => onChange({ ...value, ...patch });
  return (
    <div className="stack">
      {kinds.length > 1 && (
        <Segmented
          options={[
            { value: 'mcp', label: 'MCP server' },
            { value: 'openapi', label: 'OpenAPI spec' },
          ]}
          value={value.kind}
          onChange={(kind) => set({ kind })}
        />
      )}
      {value.kind === 'openapi' ? (
        <>
          <Field label="Spec URL" hint="The OpenAPI (3.x or Swagger 2) document. Each operation becomes a tool.">
            <TextInput value={value.url} onChange={(url) => set({ url })} placeholder="https://petstore3.swagger.io/api/v3/openapi.json" />
          </Field>
          <Field label="Base URL" hint="Where the operations are called. Empty: the servers of the spec.">
            <TextInput value={(value.openapi || {}).base_url || ''} onChange={(base_url) => set({ openapi: { ...(value.openapi || {}), base_url } })} placeholder="https://api.example.com" />
          </Field>
        </>
      ) : (
        <>
          <Field label={urlLabel} hint={urlHint}>
            <TextInput value={value.url} onChange={(url) => set({ url })} placeholder="https://mcp.example.com/mcp" />
          </Field>
          <Field label="Transport">
            <Select value={value.transport} onChange={(transport) => set({ transport })} options={TRANSPORTS} />
          </Field>
        </>
      )}
      <Field label="Headers" hint="Sent on every call, vault references accepted.">
        <HeadersInput value={value.headers} onChange={(headers) => set({ headers })} />
      </Field>
      <div className="grid cols-2">
        <Field label="Timeout (ms)">
          <NumberInput value={value.timeout} onChange={(timeout) => set({ timeout })} />
        </Field>
        <Field label="Forward the token of the caller" hint="The OAuth2 token the client called the server with replaces {input_token} in the headers.">
          <Toggle value={!!value.forward_auth} onChange={(forward_auth) => set({ forward_auth })} />
        </Field>
        <Field label="Forward who the call is for" hint="The server behind gets the end user and the conversation the client names (ChatGPT: x-openai-subject, x-openai-session) and the request id, as headers and in the _meta of the calls.">
          <Toggle value={!!value.forward_client_hints} onChange={(forward_client_hints) => set({ forward_client_hints })} />
        </Field>
      </div>
    </div>
  );
}

function SourceModal({ source, onClose }) {
  const { workspace } = useWorkspace();
  const toast = useToast();
  const [value, setValue] = useState(() => (source ? { ...emptySource(source.kind), ...source } : emptySource()));
  const [probe, setProbe] = useState(null);
  const [saving, setSaving] = useState(false);
  const save = () => {
    setSaving(true);
    const op = source ? backend.run('sources.update', workspace.id, { rid: source.id, body: value }) : backend.run('sources.create', workspace.id, { body: value });
    op.then(() => {
      toast.success('Source saved');
      onClose(true);
    })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };
  return (
    <Modal
      open
      onClose={() => onClose(false)}
      title={source ? source.name : 'New source'}
      size="wide"
      footer={
        <>
          <button className="btn" onClick={() => onClose(false)}>
            Cancel
          </button>
          <button className="btn primary" disabled={!value.name.trim() || !value.url.trim() || saving} onClick={save}>
            {saving ? 'Saving…' : 'Save'}
          </button>
        </>
      }
    >
      <Field label="Name">
        <TextInput value={value.name} onChange={(name) => setValue({ ...value, name })} placeholder="GitHub" autoFocus />
      </Field>
      <SourceFields value={value} onChange={setValue} kinds={source ? [value.kind] : ['mcp', 'openapi']} />
      <div className="row">
        <button className="btn" disabled={!value.url.trim() || (probe && probe.loading)} onClick={() => {
          setProbe({ loading: true });
          backend.run('sources.probe', workspace.id, { body: value }).then(setProbe).catch((e) => setProbe({ ok: false, error: e.message }));
        }}>
          <Icon name="play" />
          {probe && probe.loading ? 'Connecting…' : 'Test the connection'}
        </button>
        {probe && probe.ok === true && <Badge kind="positive">{probe.tools.length} tools found</Badge>}
        {probe && probe.ok === false && <Badge kind="negative">Unreachable</Badge>}
      </div>
      {probe && probe.ok === false && <div className="alert error">{probe.error}</div>}
    </Modal>
  );
}

export function SourcesPage() {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const confirm = useConfirm();
  const [editing, setEditing] = useState(null);
  const sources = useAsync(() => backend.run('sources.list', workspace.id), [workspace.id]);
  const list = sources.data || [];
  const remove = (s) =>
    confirm({
      title: `Delete ${s.name}?`,
      message: s.used_by.length ? `${s.used_by.length} server(s) use it: they stop serving its tools.` : 'No server uses it.',
      danger: true,
      confirmLabel: 'Delete',
    }).then((ok) => ok && backend.run('sources.delete', workspace.id, { rid: s.id }).then(() => sources.reload()).catch(toast.error));
  return (
    <div className="content">
      <PageHeader title="Sources" description="The MCP servers and the APIs your servers are built on. A source can feed several servers.">
        {can('config:write') && (
          <button className="btn primary" onClick={() => setEditing('new')}>
            <Icon name="plus" />
            New source
          </button>
        )}
      </PageHeader>
      <ErrorAlert error={sources.error} />
      {sources.loading && !sources.data && <Loading />}
      {sources.data && list.length === 0 && (
        <div className="card">
          <Empty title="No source yet">Point at an MCP server you run, a third-party one, or an OpenAPI spec.</Empty>
        </div>
      )}
      {list.length > 0 && (
        <div className="card">
          <table className="table">
            <thead>
              <tr>
                <th>Name</th>
                <th>Kind</th>
                <th>URL</th>
                <th>Used by</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {list.map((s) => (
                <tr key={s.id}>
                  <td>
                    <strong>{s.name}</strong>
                  </td>
                  <td>
                    <Badge>{s.kind === 'openapi' ? 'OpenAPI' : (TRANSPORTS.find((t) => t.value === s.transport) || {}).label || s.transport}</Badge>
                  </td>
                  <td className="mono small truncate" style={{ maxWidth: 360 }}>
                    {s.url}
                  </td>
                  <td>{s.used_by.length}</td>
                  <td className="row end">
                    {can('config:write') && (
                      <>
                        <button className="btn sm" onClick={() => setEditing(s)}>
                          Edit
                        </button>
                        <button className="btn sm ghost" onClick={() => remove(s)}>
                          <Icon name="trash" />
                        </button>
                      </>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {editing && (
        <SourceModal
          source={editing === 'new' ? null : editing}
          onClose={(saved) => {
            setEditing(null);
            if (saved) sources.reload();
          }}
        />
      )}
    </div>
  );
}
