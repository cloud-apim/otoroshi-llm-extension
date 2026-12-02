import { useEffect, useMemo, useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Card, Empty, ErrorAlert, Field, Loading, PageHeader, Segmented, Select, TextArea, TextInput, useAsync, useConfirm, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';
import { Link, useRouter } from '../../lib/router';

export const PROMPT_KINDS = [
  { value: 'prompt', label: 'Text' },
  { value: 'template', label: 'Messages' },
];

const ROLES = ['system', 'user', 'assistant'].map((r) => ({ value: r, label: r }));

// the arguments of a prompt: its {{name}}, @{name} and @{arguments.name} placeholders, in the order they come
export function placeholdersOf(texts) {
  const names = [];
  const add = (n) => !names.includes(n) && names.push(n);
  texts.forEach((t) => {
    for (const m of (t || '').matchAll(/\{\{\s*([A-Za-z0-9_.-]+)\s*\}\}/g)) add(m[1]);
    for (const m of (t || '').matchAll(/@\{\s*(?:arguments\.)?([A-Za-z0-9_.-]+)\s*\}/g)) add(m[1]);
  });
  return names;
}

const textsOf = (form) => (form.kind === 'prompt' ? [form.text] : form.messages.map((m) => m.content));

function MessagesEditor({ messages, onChange }) {
  const set = (idx, patch) => onChange(messages.map((m, i) => (i === idx ? { ...m, ...patch } : m)));
  const move = (idx, by) => {
    const next = [...messages];
    const [m] = next.splice(idx, 1);
    next.splice(idx + by, 0, m);
    onChange(next);
  };
  return (
    <div className="stack">
      {messages.map((m, idx) => (
        <div key={idx} className="prompt-message stack tight">
          <div className="row between">
            <div style={{ width: 160 }}>
              <Select value={m.role} onChange={(role) => set(idx, { role })} options={ROLES} />
            </div>
            <div className="row" style={{ gap: 4 }}>
              <button className="btn sm ghost" disabled={idx === 0} onClick={() => move(idx, -1)} title="Up">
                ↑
              </button>
              <button className="btn sm ghost" disabled={idx === messages.length - 1} onClick={() => move(idx, 1)} title="Down">
                ↓
              </button>
              <button className="btn sm ghost" disabled={messages.length === 1} onClick={() => onChange(messages.filter((_, i) => i !== idx))} title="Remove">
                <Icon name="x" />
              </button>
            </div>
          </div>
          <TextArea className="mono" rows={5} value={m.content} onChange={(content) => set(idx, { content })} placeholder={m.role === 'system' ? 'You are a travel agent…' : 'Plan a trip to {{city}} for {{days}} days.'} />
        </div>
      ))}
      <div className="row">
        <button className="btn sm" onClick={() => onChange([...messages, { role: messages.length && messages[messages.length - 1].role === 'user' ? 'assistant' : 'user', content: '' }])}>
          <Icon name="plus" />
          Add a message
        </button>
      </div>
    </div>
  );
}

function PromptEditor({ pid }) {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const confirm = useConfirm();
  const { navigate } = useRouter();
  const isNew = pid === 'new';
  const canWrite = can('config:write');
  const loaded = useAsync(() => (isNew ? Promise.resolve(null) : backend.run('prompts.get', workspace.id, { pid })), [workspace.id, pid]);
  const servers = useAsync(() => backend.run('servers.list', workspace.id), [workspace.id]);
  const [form, setForm] = useState(null);
  const [values, setValues] = useState({});
  const [rendered, setRendered] = useState(null);
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    if (isNew) setForm({ kind: 'prompt', name: '', description: '', text: '', messages: [{ role: 'system', content: '' }, { role: 'user', content: '' }] });
    else if (loaded.data) {
      const p = loaded.data;
      setForm({ kind: p.kind, name: p.name, description: p.description, text: p.text, messages: p.messages.length ? p.messages : [{ role: 'user', content: '' }] });
    }
  }, [isNew, loaded.data]);

  const args = useMemo(() => (form ? placeholdersOf(textsOf(form)) : []), [form]);

  if (!form) return <div className="content">{loaded.loading || isNew ? <Loading /> : <ErrorAlert error={loaded.error} />}</div>;

  const set = (patch) => setForm({ ...form, ...patch });
  const body = () => ({
    kind: form.kind,
    name: form.name,
    description: form.description,
    ...(form.kind === 'prompt' ? { text: form.text } : { messages: form.messages.filter((m) => m.content.trim()) }),
  });

  const save = () => {
    setSaving(true);
    const op = isNew ? backend.run('prompts.create', workspace.id, { body: body() }) : backend.run('prompts.update', workspace.id, { pid, body: body() });
    op.then((saved) => {
      toast.success('Prompt saved');
      if (isNew) navigate(`/workspaces/${workspace.id}/prompts/${saved.id}`, { replace: true });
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
    }).then((ok) => ok && backend.run('prompts.delete', workspace.id, { pid }).then(() => navigate(`/workspaces/${workspace.id}/prompts`)).catch(toast.error));

  const render = () => {
    setRendered({ loading: true });
    backend
      .run('prompts.render', workspace.id, { body: { prompt: body(), arguments: Object.fromEntries(args.map((a) => [a, values[a] || ''])) } })
      .then(setRendered)
      .catch((e) => setRendered({ error: e.message }));
  };

  const serverName = (sid) => ((servers.data || []).find((s) => s.id === sid) || {}).name || sid;

  return (
    <div className="content wide">
      <PageHeader title={isNew ? 'New prompt' : form.name} description={isNew ? 'A prompt your servers offer to the users of their clients.' : form.kind === 'prompt' ? 'A text' : 'Messages'}>
        <Link className="btn" to={`/workspaces/${workspace.id}/prompts`}>
          <Icon name="arrowLeft" />
          Prompts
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
          <Card title="Prompt">
            <div className="grid cols-2">
              <Field label="Name" hint="Its name in the workspace. Each server serves it under a name of its own.">
                <TextInput value={form.name} onChange={(name) => set({ name })} placeholder="Trip planner" autoFocus={isNew} />
              </Field>
              <Field label="Kind" hint={isNew ? 'A text, or messages (a system prompt, a conversation to start from).' : 'It does not change.'}>
                <Segmented options={PROMPT_KINDS} value={form.kind} onChange={(kind) => isNew && set({ kind })} />
              </Field>
            </div>
            <Field label="Description" hint="What it is for: what the users of the clients see when they pick it.">
              <TextArea value={form.description} onChange={(description) => set({ description })} rows={2} placeholder="Plans a trip: flights, hotel and weather, day by day." />
            </Field>
          </Card>
          <Card
            title={form.kind === 'prompt' ? 'Text' : 'Messages'}
            description={
              form.kind === 'prompt'
                ? 'Sent as one message. {{name}} or @{name} is an argument the user gives.'
                : 'Sent in this order. {{name}} or @{name} is an argument the user gives. MCP has no system role: a system message reaches clients as a user message.'
            }
          >
            {form.kind === 'prompt' ? (
              <TextArea className="mono" rows={10} value={form.text} onChange={(text) => set({ text })} placeholder="Plan a trip to {{city}} for {{days}} days: flights, a hotel near the center, and the weather of each day." />
            ) : (
              <MessagesEditor messages={form.messages} onChange={(messages) => set({ messages })} />
            )}
            <div className="row" style={{ gap: 6, flexWrap: 'wrap' }}>
              <span className="faint small">Arguments:</span>
              {args.length === 0 ? (
                <span className="faint small">none</span>
              ) : (
                args.map((a) => (
                  <Badge key={a}>
                    <span className="mono">{a}</span>
                  </Badge>
                ))
              )}
            </div>
          </Card>
          {!isNew && loaded.data && (
            <Card title="Servers" description="The servers that offer it, and under which name.">
              {loaded.data.used_by.length === 0 ? (
                <div className="faint small">No server offers it yet: add it in the Prompts tab of a server.</div>
              ) : (
                <div className="row" style={{ gap: 6, flexWrap: 'wrap' }}>
                  {loaded.data.used_by.map((u) => (
                    <Link key={`${u.server}-${u.name}`} className="btn sm" to={`/workspaces/${workspace.id}/servers/${u.server}?tab=prompts`}>
                      {serverName(u.server)} · <span className="mono">{u.name}</span>
                    </Link>
                  ))}
                </div>
              )}
            </Card>
          )}
        </fieldset>
        <div className="stack app-right">
          <Card title="Try it" description="What a client gets with these arguments, from what is in the form (saved or not).">
            <div className="stack tight">
              {args.map((a) => (
                <Field key={a} label={a}>
                  <TextInput value={values[a] || ''} onChange={(v) => setValues({ ...values, [a]: v })} />
                </Field>
              ))}
              <div className="row">
                <button className="btn" disabled={rendered && rendered.loading} onClick={render}>
                  <Icon name="play" />
                  Render
                </button>
              </div>
            </div>
          </Card>
          {rendered && rendered.error && <div className="alert error">{rendered.error}</div>}
          {rendered && rendered.messages && <RenderedMessages messages={rendered.messages} />}
        </div>
      </div>
    </div>
  );
}

// the messages of a prompts/get, as a client gets them
export function RenderedMessages({ messages }) {
  return (
    <div className="stack tight">
      {messages.map((m, i) => (
        <div key={i} className="card stack tight">
          <div>
            <Badge kind={m.role === 'assistant' ? 'info' : undefined}>{m.role}</Badge>
          </div>
          <div className="prompt-text small">{m.content && m.content.type === 'text' ? m.content.text : JSON.stringify(m.content)}</div>
        </div>
      ))}
    </div>
  );
}

export function PromptsPage({ sub }) {
  if (sub) return <PromptEditor key={sub} pid={sub} />;
  return <PromptsList />;
}

function PromptsList() {
  const { workspace } = useWorkspace();
  const can = useCan();
  const { navigate } = useRouter();
  const prompts = useAsync(() => backend.run('prompts.list', workspace.id), [workspace.id]);
  const list = prompts.data || [];
  const open = (id) => navigate(`/workspaces/${workspace.id}/prompts/${id}`);
  return (
    <div className="content">
      <PageHeader title="Prompts" description="Prompts your servers offer to the users of their clients: a text or messages, with arguments the user gives.">
        {can('config:write') && (
          <button className="btn primary" onClick={() => open('new')}>
            <Icon name="plus" />
            New prompt
          </button>
        )}
      </PageHeader>
      <ErrorAlert error={prompts.error} />
      {prompts.loading && !prompts.data && <Loading />}
      {prompts.data && list.length === 0 && (
        <div className="card">
          <Empty title="No prompt yet">Write the prompts your users would otherwise type again and again — a trip plan, a review of a booking — and let the servers offer them.</Empty>
        </div>
      )}
      {list.length > 0 && (
        <div className="card">
          <table className="table">
            <thead>
              <tr>
                <th>Prompt</th>
                <th>Kind</th>
                <th>Description</th>
                <th>Arguments</th>
                <th>Servers</th>
              </tr>
            </thead>
            <tbody>
              {list.map((p) => (
                <tr key={p.id} className="clickable" onClick={() => open(p.id)}>
                  <td>
                    {p.name} {p.version && <Badge title="A copy made for this version of a published server">{p.version}</Badge>}
                  </td>
                  <td>
                    <Badge>{(PROMPT_KINDS.find((k) => k.value === p.kind) || {}).label || p.kind}</Badge>
                  </td>
                  <td className="muted small truncate" style={{ maxWidth: 380 }}>
                    {p.description}
                  </td>
                  <td className="mono small">{p.arguments.join(', ') || '—'}</td>
                  <td>{p.used_by.length}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
