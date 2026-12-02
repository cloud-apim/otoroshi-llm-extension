import { useEffect, useMemo, useRef, useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Checks, Drawer, Empty, ErrorAlert, Field, Loading, Modal, NumberInput, Select, TextArea, TextInput, Toggle, useAsync, useConfirm, useToast } from '../../components/ui';
import { Markdown } from '../../components/Markdown';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';
import { bootstrap } from '../../lib/bootstrap';
import { Link, useRouter } from '../../lib/router';
import { fmtCost, fmtInt, fmtMs, fmtRelative } from '../../lib/format';
import { appOf, TestAs } from '../components/playground';
import { ToolApp } from '../components/apphost';
import { JsonBlock, ToolResult } from '../components/toolresult';
import {
  chatApi,
  chatgptHints,
  DEFAULT_CHAT_SETTINGS,
  DEFAULT_SYSTEM_PROMPT,
  functionNames,
  functionTools,
  historyFor,
  lastChoice,
  needsApproval,
  newId,
  POLICIES,
  profileDiffers,
  profileOf,
  rememberChoice,
  resultForModel,
  streamCompletion,
  systemPromptOf,
  titleOf,
  toMarkdown,
  totalsOf,
  withProfile,
} from '../lib/chat';

const EFFORTS = [
  { value: '', label: 'The default of the model' },
  { value: 'low', label: 'Low' },
  { value: 'medium', label: 'Medium' },
  { value: 'high', label: 'High' },
];

// a result kept in a conversation: a big one is cut, the model already read it
const MAX_KEPT = 200 * 1024;
const kept = (result) => (result && JSON.stringify(result).length > MAX_KEPT ? { content: [{ type: 'text', text: `${resultForModel({ result }).substring(0, 4000)}… (cut: the result was larger than 200 KB)` }] } : result);

const parseArgs = (text) => {
  try {
    const v = JSON.parse(text || '{}');
    return v && typeof v === 'object' && !Array.isArray(v) ? v : {};
  } catch (e) {
    return {};
  }
};

function download(name, type, text) {
  const url = URL.createObjectURL(new Blob([text], { type }));
  const a = document.createElement('a');
  a.href = url;
  a.download = name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

const providerLabel = (p) => (p ? (p.model ? `${p.name} · ${p.model}` : p.name) : '—');

// the model of the conversation: the one of the provider, or another one it serves when it lets callers choose
const OTHER_MODEL = '__other_model__';

// the model of the conversation: a select like the server and the provider ones, the models the provider lists, or a
// model typed by hand ("Another model…", or when the provider does not list its models)
function ModelPicker({ workspace, provider, value, onChange, disabled }) {
  const models = useAsync(() => (provider ? chatApi.providerModels(workspace.id, provider.id) : Promise.resolve(null)), [workspace.id, provider && provider.id]);
  const [typing, setTyping] = useState(false);
  useEffect(() => setTyping(false), [provider && provider.id]);
  if (!provider) return null;
  const m = models.data;
  const own = (m && m.default) || provider.model || '';
  const can = provider.can_choose_model !== false && !(m && m.can_choose_model === false);
  const listed = ((m && m.models) || []).filter((x) => x !== own);
  if (!can) {
    return (
      <Select className="model-picker" value="" onChange={() => {}} options={[]} placeholder={own || 'the model of the provider'} disabled title="The provider always uses its own model" />
    );
  }
  if (typing || (!models.loading && listed.length === 0)) {
    return (
      <input
        className="input model-picker"
        value={value || ''}
        placeholder={own || 'the default model'}
        title={m && m.error ? `The provider does not list its models (${m.error}): type one` : 'The model of the conversation: empty for the one of the provider'}
        disabled={disabled}
        autoFocus={typing}
        onChange={(e) => onChange(e.target.value.trim() || null)}
        onBlur={(e) => {
          if (!e.target.value.trim()) setTyping(false);
        }}
      />
    );
  }
  const options = [
    ...listed.map((x) => ({ value: x, label: x })),
    ...(value && value !== own && !listed.includes(value) ? [{ value, label: value }] : []),
    { value: OTHER_MODEL, label: 'Another model…' },
  ];
  return (
    <Select
      className="model-picker"
      value={value && value !== own ? value : ''}
      onChange={(v) => {
        if (v === OTHER_MODEL) setTyping(true);
        else onChange(v || null);
      }}
      options={options}
      placeholder={models.loading ? 'Loading the models…' : own ? `${own} (default)` : 'The default model'}
      disabled={disabled}
      title="The model of the conversation"
    />
  );
}

function ConversationList({ list, current, onOpen, onNew, onDelete, onRename }) {
  const [q, setQ] = useState('');
  const [renaming, setRenaming] = useState(null);
  const shown = (list || []).filter((c) => !q || (c.title || '').toLowerCase().includes(q.toLowerCase()));
  return (
    <aside className="chat-side">
      <button className="btn primary" onClick={onNew}>
        <Icon name="plus" />
        New conversation
      </button>
      <input className="input" placeholder="Search" value={q} onChange={(e) => setQ(e.target.value)} />
      <div className="stack tight">
        {shown.length === 0 && <div className="faint small">No conversation yet.</div>}
        {shown.map((c) =>
          renaming && renaming.id === c.id ? (
            <input
              key={c.id}
              className="input small"
              autoFocus
              value={renaming.title}
              onChange={(e) => setRenaming({ ...renaming, title: e.target.value })}
              onBlur={() => setRenaming(null)}
              onKeyDown={(e) => {
                if (e.key === 'Escape') setRenaming(null);
                if (e.key === 'Enter' && renaming.title.trim()) {
                  onRename(c.id, renaming.title.trim());
                  setRenaming(null);
                }
              }}
            />
          ) : (
            <div key={c.id} className={`conv-item ${current === c.id ? 'active' : ''}`} onClick={() => onOpen(c.id)}>
              <div className="grow" style={{ minWidth: 0 }}>
                <div className="truncate">{c.title || 'Conversation'}</div>
                <div className="faint small">{c.updated_at ? fmtRelative(c.updated_at) : ''}</div>
              </div>
              <span className="conv-actions">
                <button
                  className="copy-btn"
                  title="Rename"
                  onClick={(e) => {
                    e.stopPropagation();
                    setRenaming({ id: c.id, title: c.title || '' });
                  }}
                >
                  <Icon name="edit" />
                </button>
                <button
                  className="copy-btn del"
                  title="Delete"
                  onClick={(e) => {
                    e.stopPropagation();
                    onDelete(c);
                  }}
                >
                  <Icon name="trash" />
                </button>
              </span>
            </div>
          )
        )}
      </div>
    </aside>
  );
}

// a call of a tool in the conversation: asked by the model (or by an app), waiting for the go of the user, answered
function ToolCallCard({ call, message, tool, approval, onApprove, renderApp }) {
  const { workspace } = useWorkspace();
  const [open, setOpen] = useState(false);
  const args = message ? message.arguments : parseArgs(call.arguments);
  const failed = message && message.failed;
  const waiting = approval && approval.call.id === call.id;
  return (
    <div className={`tool-call ${failed ? 'failed' : ''}`}>
      <div className="row between" onClick={() => message && setOpen(!open)} style={{ cursor: message ? 'pointer' : 'default' }}>
        <div className="row" style={{ gap: 8, minWidth: 0 }}>
          <Icon name="wrench" />
          <span className="mono strong truncate">{call.name}</span>
          {message && message.by === 'app' && <Badge kind="info">called by its app</Badge>}
          {tool && tool.annotations && tool.annotations.readOnlyHint && <Badge>read only</Badge>}
          {tool && tool.annotations && tool.annotations.destructiveHint && <Badge kind="negative">destructive</Badge>}
        </div>
        <div className="row" style={{ gap: 8 }}>
          {!message && !waiting && <span className="faint small">running…</span>}
          {message && message.denied && <Badge kind="warning">not allowed</Badge>}
          {message && !message.denied && (failed ? <Badge kind="negative">failed</Badge> : <Badge kind="positive">ok</Badge>)}
          {message && message.duration_ms !== undefined && <span className="faint small">{fmtMs(message.duration_ms)}</span>}
          {message && <Icon name="chevron" />}
        </div>
      </div>
      {waiting && (
        <div className="stack tight" style={{ marginTop: 10 }}>
          <JsonBlock value={args} maxHeight={200} />
          <div className="row">
            <span className="muted small grow">The model wants to call this tool.</span>
            <button className="btn sm" onClick={() => onApprove(false)}>
              Deny
            </button>
            <button className="btn sm primary" onClick={() => onApprove(true)}>
              Allow
            </button>
          </div>
        </div>
      )}
      {open && message && (
        <div className="stack tight" style={{ marginTop: 10 }}>
          <span className="label-small">Arguments</span>
          <JsonBlock value={args} maxHeight={200} />
          {!message.denied && <ToolResult envelope={{ result: message.result, error: message.error, duration_ms: message.duration_ms }} />}
          {message.request_id && (
            <span className="faint small">
              request <Link className="mono" to={`/workspaces/${workspace.id}/audit?request=${encodeURIComponent(message.request_id)}`}>{message.request_id}</Link>
            </span>
          )}
        </div>
      )}
      {message && !message.denied && !failed && tool && appOf(tool) && message.result && renderApp(message, tool)}
    </div>
  );
}

function AnswerMeta({ meta, provider }) {
  if (!meta) return null;
  const u = meta.usage || {};
  const cost = meta.costs && meta.costs.total_cost;
  return (
    <div className="meta">
      <span>{provider ? `${provider.name} · ${meta.model || provider.model || ''}` : meta.model || '—'}</span>
      {u.total_tokens !== undefined && (
        <span title="prompt / completion tokens">
          {fmtInt(u.prompt_tokens)} → {fmtInt(u.completion_tokens)} tokens
        </span>
      )}
      {cost !== undefined && cost !== null && <span>{fmtCost(cost)}</span>}
      {meta.ttft !== null && meta.ttft !== undefined && <span title="time to the first token">ttft {fmtMs(meta.ttft)}</span>}
      <span>{fmtMs(meta.duration)}</span>
    </div>
  );
}

/**
 * The test profiles of the workspace from a conversation: the one it uses, saved again with what changed, a new one
 * made of the conversation, the one new conversations start with.
 */
function ProfilePart({ workspace, conv, profiles, onProfiles, onChange }) {
  const can = useCan();
  const toast = useToast();
  const confirm = useConfirm();
  const [saving, setSaving] = useState(null);
  const current = profiles.find((p) => p.id === conv.profile) || null;
  const write = can('config:write');
  const changed = current && profileDiffers(conv, current);
  const run = (op, input, message) =>
    backend
      .run(op, workspace.id, input)
      .then((saved) => {
        toast.success(message);
        onProfiles();
        return saved;
      })
      .catch((e) => {
        toast.error(e);
        throw e;
      });
  return (
    <div className="stack tight profile-part">
      <div className="row between">
        <span className="label-small">Test profile</span>
        {current ? (
          <span className="row" style={{ gap: 6 }}>
            <strong className="small">{current.name}</strong>
            {current.default && <Badge kind="info">for new conversations</Badge>}
            {changed && <Badge kind="warning">changed here</Badge>}
          </span>
        ) : (
          <span className="faint small">none: the settings of this conversation only</span>
        )}
      </div>
      {write && (
        <div className="row" style={{ gap: 6, flexWrap: 'wrap' }}>
          {current && changed && (
            <button className="btn sm" onClick={() => run('chat.profiles.update', { pid: current.id, body: profileOf(conv) }, `${current.name} saved`).catch(() => {})}>
              Save into {current.name}
            </button>
          )}
          <button className="btn sm" onClick={() => setSaving({ name: '', description: '', default: profiles.length === 0 })}>
            <Icon name="plus" />
            Save as a profile
          </button>
          {current && (
            <button className="btn sm ghost" onClick={() => run('chat.profiles.update', { pid: current.id, body: { default: !current.default } }, current.default ? 'New conversations start without a profile' : `New conversations start with ${current.name}`).catch(() => {})}>
              {current.default ? 'Not for new conversations' : 'Use for new conversations'}
            </button>
          )}
          {current && (
            <button
              className="btn sm ghost"
              onClick={() =>
                confirm({ title: `Delete the profile ${current.name}?`, message: 'The conversations made with it keep their settings.', danger: true, confirmLabel: 'Delete' }).then(
                  (ok) => ok && run('chat.profiles.delete', { pid: current.id }, 'Profile deleted').then(() => onChange({ ...conv, profile: null })).catch(() => {})
                )
              }
            >
              <Icon name="trash" />
            </button>
          )}
        </div>
      )}
      {saving && (
        <Modal
          open
          onClose={() => setSaving(null)}
          title="A new test profile"
          footer={
            <>
              <button className="btn" onClick={() => setSaving(null)}>
                Cancel
              </button>
              <button
                className="btn primary"
                disabled={!saving.name.trim()}
                onClick={() =>
                  run('chat.profiles.create', { body: { ...profileOf(conv), name: saving.name.trim(), description: saving.description, default: saving.default } }, 'Profile saved')
                    .then((p) => {
                      setSaving(null);
                      onChange({ ...conv, profile: p.id });
                    })
                    .catch(() => {})
                }
              >
                Save
              </button>
            </>
          }
        >
          <div className="stack">
            <div className="faint small">The model, the settings, the system prompt, who the tools are called as and how they are approved: what this conversation has now, for every tester of the workspace.</div>
            <Field label="Name">
              <TextInput value={saving.name} onChange={(name) => setSaving({ ...saving, name })} placeholder="OpenAI reviewer" autoFocus />
            </Field>
            <Field label="Description">
              <TextInput value={saving.description} onChange={(description) => setSaving({ ...saving, description })} placeholder="What it tests" />
            </Field>
            <label className="check">
              <Toggle value={!!saving.default} onChange={(v) => setSaving({ ...saving, default: v })} />
              New conversations start with it
            </label>
          </div>
        </Modal>
      )}
    </div>
  );
}

function SettingsDrawer({ open, onClose, conv, onChange, tools, workspace, server, profiles, onProfiles }) {
  const s = conv.settings;
  const set = (patch) => onChange({ ...conv, settings: { ...s, ...patch } });
  const enabled = tools.map((t) => t.name).filter((n) => !(s.disabled_tools || []).includes(n));
  return (
    <Drawer title="Conversation settings" open={open} onClose={onClose}>
      <div className="stack">
        <ProfilePart workspace={workspace} conv={conv} profiles={profiles} onProfiles={onProfiles} onChange={onChange} />
        <Field label="System prompt" hint="{server_name}, {server_description}, {instructions}, {date} and {user} are filled in. {apps} becomes the rule that has the model call first the tools showing their result in an app (nothing when no tool has one).">
          <TextArea className="mono" rows={14} value={s.system === null ? DEFAULT_SYSTEM_PROMPT : s.system} onChange={(system) => set({ system })} />
        </Field>
        {s.system !== null && (
          <div className="row">
            <button className="btn sm" onClick={() => set({ system: null })}>
              Back to the default prompt
            </button>
          </div>
        )}
        {server && server.instructions && <div className="faint small">The instructions of the server are added to it.</div>}
        <div className="grid cols-2">
          <Field label="Temperature" hint="Empty: the one of the provider.">
            <NumberInput value={s.temperature} onChange={(temperature) => set({ temperature })} step="0.1" min="0" max="2" />
          </Field>
          <Field label="Max tokens">
            <NumberInput value={s.max_tokens} onChange={(max_tokens) => set({ max_tokens })} min="1" />
          </Field>
          <Field label="Reasoning effort">
            <Select value={s.reasoning_effort || ''} onChange={(reasoning_effort) => set({ reasoning_effort })} options={EFFORTS} />
          </Field>
          <Field label="Steps per answer" hint="Calls of the model in one turn, at most.">
            <NumberInput value={s.max_steps} onChange={(max_steps) => set({ max_steps: max_steps || 1 })} min="1" max="50" allowEmpty={false} />
          </Field>
        </div>
        <Field label="Tool calls">
          <Select value={s.policy} onChange={(policy) => set({ policy })} options={POLICIES} />
        </Field>
        <TestAs workspace={workspace} value={s.as} onChange={(as) => set({ as })} />
        <Field label="Call the tools the way ChatGPT does" hint="Their _meta carries an anonymized end user (openai/subject), the conversation (openai/session) and the locale: what a server published in ChatGPT receives.">
          <Toggle value={s.client_hints !== false} onChange={(client_hints) => set({ client_hints })} />
        </Field>
        <Field label={`Tools the model gets (${enabled.length} / ${tools.length})`}>
          <Checks options={tools.map((t) => ({ value: t.name, label: t.name }))} value={enabled} onChange={(v) => set({ disabled_tools: tools.map((t) => t.name).filter((n) => !v.includes(n)) })} />
        </Field>
      </div>
    </Drawer>
  );
}

function DebugDrawer({ open, onClose, conv }) {
  return (
    <Drawer title="Debug" open={open} onClose={onClose}>
      <div className="stack">
        {(conv.messages || []).filter((m) => m.role !== 'user').length === 0 && <div className="faint small">Nothing yet.</div>}
        {(conv.messages || []).map((m) => {
          if (m.role === 'assistant' && m.debug)
            return (
              <details key={m.id} className="debug-step">
                <summary>
                  <strong>Model</strong> <span className="faint small">{(m.tool_calls || []).length > 0 ? `${m.tool_calls.length} tool call(s)` : 'answer'}</span>
                  {m.meta && m.meta.request_id && <span className="faint small mono"> · {m.meta.request_id}</span>}
                </summary>
                <span className="label-small">Request</span>
                <JsonBlock value={m.debug.request} maxHeight={300} />
                <span className="label-small">Response</span>
                <JsonBlock value={m.debug.response} maxHeight={300} />
              </details>
            );
          if (m.role === 'tool')
            return (
              <details key={m.id} className="debug-step">
                <summary>
                  <strong>tools/call</strong> <span className="mono small">{m.name}</span> {m.failed && <Badge kind="negative">failed</Badge>}
                </summary>
                <JsonBlock value={{ jsonrpc: '2.0', method: 'tools/call', params: { name: m.name, arguments: m.arguments } }} maxHeight={200} />
                <JsonBlock value={m.error ? { error: m.error } : { result: m.result }} maxHeight={300} />
              </details>
            );
          return null;
        })}
      </div>
    </Drawer>
  );
}

function newConversation(server, provider, model) {
  return {
    id: newId('conv'),
    title: 'New conversation',
    server: server || null,
    provider: provider || null,
    model: model || null,
    settings: { ...DEFAULT_CHAT_SETTINGS },
    messages: [],
    context: null,
    created_at: Date.now(),
  };
}

export function ChatPage() {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const confirm = useConfirm();
  const servers = useAsync(() => backend.run('servers.list', workspace.id), [workspace.id]);
  const providers = useAsync(() => chatApi.models(workspace.id), [workspace.id]);
  const list = useAsync(() => chatApi.list(workspace.id), [workspace.id]);
  const profiles = useAsync(() => backend.run('chat.profiles.list', workspace.id).catch(() => []), [workspace.id]);
  const [conv, setConv] = useState(null);
  const convRef = useRef(null);
  const [temporary, setTemporary] = useState(false);
  const temporaryRef = useRef(false);
  const { query } = useRouter();
  const [input, setInput] = useState(query.prompt || '');
  const [pickedPrompt, setPickedPrompt] = useState(null);
  const [busy, setBusy] = useState(false);
  const [streaming, setStreaming] = useState(null);
  const [approval, setApproval] = useState(null);
  const [editing, setEditing] = useState(null);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [debugOpen, setDebugOpen] = useState(false);
  const abort = useRef(null);
  const stopped = useRef(false);
  const bottom = useRef(null);

  const serverList = servers.data || [];
  const providerList = providers.data || [];
  const profileList = profiles.data || [];
  // a profile is only applied with a provider the user can use
  const usable = (p) => p && (!p.provider || providerList.some((x) => x.id === p.provider));
  const defaultProfile = profileList.find((p) => p.default && usable(p)) || null;
  const server = conv ? serverList.find((s) => s.id === conv.server) : null;
  const provider = conv ? providerList.find((p) => p.id === conv.provider) : null;
  const preview = useAsync(
    () => (conv && conv.server ? backend.run('servers.preview', workspace.id, { sid: conv.server, body: { as: conv.settings.as ? { apikey: conv.settings.as } : {} } }) : Promise.resolve(null)),
    [workspace.id, conv && conv.server, conv && conv.settings.as]
  );
  const allTools = (preview.data && preview.data.tools) || [];
  const tools = allTools.filter((t) => !((conv && conv.settings.disabled_tools) || []).includes(t.name));

  // a first conversation, on the default model of the workspace and the first server
  useEffect(() => {
    if (conv || !servers.data || !providers.data || !profiles.data) return;
    // the provider and the model last used here, else the model of the workspace, else the first one
    const last = lastChoice(workspace.id);
    const preferred = (workspace.settings && workspace.settings.chat_provider) || null;
    const fromLast = last && providerList.find((x) => x.id === last.provider);
    const p = fromLast || providerList.find((x) => x.id === preferred) || providerList[0];
    // a server and a prompt given by the page that opened the chat (a test case of a submission)
    const asked = query.server && serverList.find((x) => x.id === query.server);
    const fresh0 = newConversation((asked || serverList[0] || {}).id, p && p.id, fromLast ? last.model : null);
    // the profile new conversations start with, if the workspace has one
    const started = defaultProfile ? withProfile(fresh0, defaultProfile) : fresh0;
    commit(asked ? { ...started, server: asked.id } : started, false);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [servers.data, providers.data, profiles.data]);

  useEffect(() => {
    if (bottom.current) bottom.current.scrollIntoView({ block: 'end' });
  }, [conv && conv.messages.length, streaming && streaming.content.length, approval]);

  function commit(next, persist = true) {
    convRef.current = next;
    setConv(next);
    if (persist && !temporaryRef.current && next.messages.length > 0) {
      chatApi
        .save(workspace.id, next)
        .then(() => list.reload())
        .catch((e) => toast.error(`The conversation could not be saved: ${e.message}`));
    }
  }
  const patch = (fn, persist = true) => commit(fn(convRef.current), persist);
  const append = (message) => patch((c) => ({ ...c, messages: [...c.messages, message] }));

  const rpc = async (method, params) => {
    const hinted = method === 'tools/call' && convRef.current.settings.client_hints !== false
      ? { ...params, _meta: { ...(params._meta || {}), ...(await chatgptHints(convRef.current.id, bootstrap.user && bootstrap.user.email)) } }
      : params;
    return backend.run('servers.rpc', workspace.id, {
      sid: convRef.current.server,
      body: { method, params: hinted, as: { ...(convRef.current.settings.as ? { apikey: convRef.current.settings.as } : {}), client: 'mcp-studio-chat' } },
    });
  };

  // a call of a tool of the server, by the model or by an app, kept in the conversation
  async function runTool(name, args, by, callId) {
    const started = Date.now();
    let envelope;
    try {
      envelope = await rpc('tools/call', { name, arguments: args });
    } catch (e) {
      envelope = { error: { code: e.status || 0, message: e.message } };
    }
    const failed = !!(envelope.error || (envelope.result && envelope.result.isError));
    append({
      id: newId('msg'),
      role: 'tool',
      tool_call_id: callId,
      name,
      by,
      arguments: args,
      content: resultForModel(envelope),
      result: kept(envelope.result || null),
      error: envelope.error || null,
      failed,
      duration_ms: envelope.duration_ms !== undefined ? envelope.duration_ms : Date.now() - started,
      request_id: envelope.request_id || null,
      at: Date.now(),
    });
    return envelope;
  }

  const askApproval = (call, tool) => new Promise((resolve) => setApproval({ call, tool, resolve }));
  const answerApproval = (ok) => {
    if (approval) approval.resolve(ok);
    setApproval(null);
  };

  // one turn: the model is asked, its tool calls are run, and it is asked again until it answers without one
  async function runTurn() {
    setBusy(true);
    stopped.current = false;
    try {
      const names = functionNames(tools);
      const s = convRef.current.settings;
      for (let step = 0; step < (s.max_steps || 10); step++) {
        if (stopped.current) break;
        const c = convRef.current;
        const system = systemPromptOf(c.settings.system, {
          server,
          instructions: server && server.instructions,
          user: bootstrap.user && bootstrap.user.name,
          apps: tools.filter(appOf).map((t) => names.toModel[t.name]),
        });
        const body = {
          provider: c.provider,
          ...(c.model ? { model: c.model } : {}),
          messages: [{ role: 'system', content: system }, ...historyFor(c.messages, names, c.context)],
          ...(tools.length > 0 ? { tools: functionTools(tools, names), tool_choice: 'auto' } : {}),
          ...(s.temperature !== null && s.temperature !== undefined ? { temperature: s.temperature } : {}),
          ...(s.max_tokens ? { max_tokens: s.max_tokens } : {}),
          ...(s.reasoning_effort ? { reasoning_effort: s.reasoning_effort } : {}),
        };
        const controller = new AbortController();
        abort.current = controller;
        setStreaming({ content: '', reasoning: '' });
        let answer;
        try {
          answer = await streamCompletion({ wsId: workspace.id, body, signal: controller.signal, onDelta: (content, reasoning) => setStreaming({ content, reasoning }) });
        } catch (e) {
          if (controller.signal.aborted) {
            append({ id: newId('msg'), role: 'assistant', content: '', stopped: true, at: Date.now() });
          } else {
            append({ id: newId('msg'), role: 'assistant', content: e.message, error: true, at: Date.now(), debug: { request: body, response: { error: e.message } } });
          }
          break;
        } finally {
          setStreaming(null);
        }
        const calls = answer.toolCalls.map((tc) => ({ ...tc, name: names.fromModel[tc.name] || tc.name }));
        append({
          id: newId('msg'),
          role: 'assistant',
          content: answer.content,
          reasoning: answer.reasoning,
          tool_calls: calls,
          at: Date.now(),
          meta: { usage: answer.usage, costs: answer.costs, model: answer.model, ttft: answer.ttft, duration: answer.duration, finish_reason: answer.finishReason, request_id: answer.requestId, provider: c.provider },
          debug: { request: body, response: { content: answer.content, reasoning: answer.reasoning || undefined, tool_calls: answer.toolCalls, usage: answer.usage, costs: answer.costs, finish_reason: answer.finishReason } },
        });
        if (calls.length === 0) break;
        for (const call of calls) {
          if (stopped.current) break;
          const tool = tools.find((t) => t.name === call.name);
          if (!tool) {
            append({ id: newId('msg'), role: 'tool', tool_call_id: call.id, name: call.name, by: 'model', arguments: parseArgs(call.arguments), content: `There is no tool named ${call.name}.`, error: { code: -32602, message: 'unknown tool' }, failed: true, duration_ms: 0, at: Date.now() });
            continue;
          }
          const ok = needsApproval(convRef.current.settings.policy, tool) ? await askApproval(call, tool) : true;
          if (stopped.current) break;
          if (!ok) {
            append({ id: newId('msg'), role: 'tool', tool_call_id: call.id, name: call.name, by: 'model', arguments: parseArgs(call.arguments), content: 'The user did not allow this call.', denied: true, at: Date.now() });
            continue;
          }
          await runTool(call.name, parseArgs(call.arguments), 'model', call.id);
        }
      }
    } finally {
      abort.current = null;
      setBusy(false);
    }
  }

  // the prompts of the server: a user picks one with `/`, gives its arguments, and gets its messages
  const serverPrompts = (preview.data && preview.data.prompts) || [];
  const slash = /^\/([A-Za-z0-9_.-]*)$/.exec(input);
  const promptMatches =
    slash && !pickedPrompt ? serverPrompts.filter((p) => `${p.name} ${p.title || ''}`.toLowerCase().includes(slash[1].toLowerCase())).slice(0, 8) : [];
  const usePrompt = async (prompt, values) => {
    const envelope = await rpc('prompts/get', { name: prompt.name, arguments: values });
    if (envelope.error) throw new Error(envelope.error.message || 'the prompt could not be read');
    const msgs = ((envelope.result && envelope.result.messages) || []).map((m) => ({
      role: m.role === 'assistant' ? 'assistant' : 'user',
      text: m.content && m.content.type === 'text' ? m.content.text : JSON.stringify(m.content),
    }));
    // the last user message is the one to send, the ones before it start the conversation
    const last = msgs.length && msgs[msgs.length - 1].role === 'user' ? msgs.pop() : null;
    if (msgs.length) patch((c) => ({ ...c, messages: [...c.messages, ...msgs.map((m) => ({ id: newId('msg'), role: m.role, content: m.text, at: Date.now(), prompt: prompt.name }))] }));
    setInput(last ? last.text : '');
    setPickedPrompt(null);
  };
  const choosePrompt = (p) => {
    setInput('');
    if ((p.arguments || []).length === 0) usePrompt(p, {}).catch(toast.error);
    else setPickedPrompt({ prompt: p, values: {} });
  };

  const send = (text) => {
    const content = (text || '').trim();
    if (!content || busy || !convRef.current) return;
    const first = convRef.current.messages.length === 0;
    rememberChoice(workspace.id, convRef.current.provider, convRef.current.model);
    patch((c) => ({ ...c, title: first ? titleOf(content) : c.title, messages: [...c.messages, { id: newId('msg'), role: 'user', content, at: Date.now() }] }));
    setInput('');
    runTurn();
  };

  const stop = () => {
    stopped.current = true;
    if (abort.current) abort.current.abort();
    if (approval) answerApproval(false);
  };

  // the answers after the last message of the user go, and the model answers it again
  const regenerate = () => {
    const msgs = convRef.current.messages;
    let last = msgs.length - 1;
    while (last >= 0 && msgs[last].role !== 'user') last--;
    if (last < 0) return;
    patch((c) => ({ ...c, messages: c.messages.slice(0, last + 1) }));
    runTurn();
  };

  // a message out of the conversation, the model never reads it again: an answer goes with the results of its tool
  // calls (a result without its call is refused by the models), a question alone
  const removeMessage = (messageId) => {
    if (busy) return;
    const target = convRef.current.messages.find((m) => m.id === messageId);
    if (!target) return;
    const calls = new Set((target.tool_calls || []).map((c) => c.id));
    if (editing && editing.id === messageId) setEditing(null);
    patch((c) => ({ ...c, messages: c.messages.filter((m) => m.id !== messageId && !(m.role === 'tool' && m.tool_call_id && calls.has(m.tool_call_id))) }));
  };

  const resend = (messageId, text) => {
    const idx = convRef.current.messages.findIndex((m) => m.id === messageId);
    if (idx < 0 || !text.trim()) return;
    setEditing(null);
    patch((c) => ({ ...c, messages: [...c.messages.slice(0, idx), { ...c.messages[idx], content: text.trim(), at: Date.now() }] }));
    runTurn();
  };

  const open = (cid) => {
    if (busy) return;
    chatApi
      .get(workspace.id, cid)
      .then((c) => {
        temporaryRef.current = false;
        setTemporary(false);
        commit({ ...newConversation(), ...c, settings: { ...DEFAULT_CHAT_SETTINGS, ...(c.settings || {}) } }, false);
      })
      .catch(toast.error);
  };

  const fresh = () => {
    if (busy) return;
    const next = newConversation(conv && conv.server, conv && conv.provider, conv && conv.model);
    // the profile of the conversation left, else the one of the workspace
    const p = (conv && profileList.find((x) => x.id === conv.profile && usable(x))) || defaultProfile;
    commit(p ? { ...withProfile(next, p), server: next.server || p.server } : next, false);
  };

  const remove = (c) =>
    confirm({ title: `Delete ${c.title || 'this conversation'}?`, danger: true, confirmLabel: 'Delete' }).then(
      (ok) =>
        ok &&
        chatApi
          .remove(workspace.id, c.id)
          .then(() => {
            list.reload();
            if (conv && conv.id === c.id) fresh();
          })
          .catch(toast.error)
    );

  const rename = (cid, title) => {
    if (conv && conv.id === cid) patch((c) => ({ ...c, title }));
    else
      chatApi
        .get(workspace.id, cid)
        .then((c) => chatApi.save(workspace.id, { ...c, title }))
        .then(() => list.reload())
        .catch(toast.error);
  };

  const totals = useMemo(() => totalsOf(conv && conv.messages), [conv]);

  // the apps of the tools, in the conversation: what they say goes to the conversation, the calls they make are run
  const renderApp = (message, tool) => (
    <div className="chat-app" key={`app-${message.id}`}>
      <ToolApp
        uri={appOf(tool)}
        tool={tool}
        args={message.arguments}
        result={message.result}
        callTool={(name, args) => runTool(name, args, 'app', null).then((e) => (e.error ? Promise.reject(new Error(e.error.message)) : e.result))}
        readResource={(uri) => rpc('resources/read', { uri }).then((e) => (e.error ? Promise.reject(new Error(e.error.message)) : e.result))}
        onMessage={(params) => {
          const text = ((params && params.content) || []).map((c) => c.text).filter(Boolean).join('\n');
          if (!text) return Promise.resolve({});
          if (busy) return Promise.reject(new Error('the model is answering, try again once it is done'));
          send(text);
          return Promise.resolve({});
        }}
        onModelContext={(params) => {
          const text = ((params && params.content) || []).map((c) => c.text).filter(Boolean).join('\n') || (params && params.structuredContent ? JSON.stringify(params.structuredContent) : '');
          patch((c) => ({ ...c, context: text || null }));
        }}
      />
    </div>
  );

  if (servers.error || providers.error) {
    return (
      <div className="content">
        <ErrorAlert error={servers.error || providers.error} />
      </div>
    );
  }
  if (!conv) {
    return (
      <div className="content">
        {servers.data && providers.data && (serverList.length === 0 || providerList.length === 0) ? (
          <div className="card">
            <Empty title={serverList.length === 0 ? 'No server to test' : 'No model to talk with'}>
              {serverList.length === 0 ? 'Create a server first: the chat tests it with a model.' : 'The chat needs an LLM provider of the extension that you can use.'}
            </Empty>
          </div>
        ) : (
          <Loading />
        )}
      </div>
    );
  }

  const messages = conv.messages;
  const toolMessages = Object.fromEntries(messages.filter((m) => m.role === 'tool' && m.tool_call_id).map((m) => [m.tool_call_id, m]));
  const lastAssistant = [...messages].reverse().find((m) => m.role === 'assistant');
  const providerOf = (id) => providerList.find((p) => p.id === id);
  const toolOf = (name) => allTools.find((t) => t.name === name);

  return (
    <div className="chat grow mcp-chat">
      <ConversationList list={list.data} current={conv.id} onOpen={open} onNew={fresh} onDelete={remove} onRename={rename} />
      <div className="chat-main">
        <div className="chat-head">
          {profileList.length > 0 && (
            <Select
              className="profile-picker"
              value={conv.profile || ''}
              onChange={(pid) => {
                const p = profileList.find((x) => x.id === pid);
                if (!p) return patch((c) => ({ ...c, profile: null }), messages.length > 0);
                if (!usable(p)) return toast.error(new Error(`The provider of ${p.name} can not be used here`));
                if (p.provider) rememberChoice(workspace.id, p.provider, p.model || null);
                patch((c) => withProfile(c, p), messages.length > 0);
              }}
              options={profileList.map((p) => ({ value: p.id, label: profileDiffers(conv, p) && p.id === conv.profile ? `${p.name} (changed)` : p.name }))}
              placeholder="No profile"
              disabled={busy}
              title="A test profile of the workspace: its model, its settings, its prompt, who the tools are called as"
            />
          )}
          <Select value={conv.server || ''} onChange={(sid) => patch((c) => ({ ...c, server: sid }), messages.length > 0)} options={serverList.map((s) => ({ value: s.id, label: s.name }))} disabled={busy} />
          <Select
            value={conv.provider || ''}
            onChange={(pid) => {
              rememberChoice(workspace.id, pid, null);
              patch((c) => ({ ...c, provider: pid, model: null }), messages.length > 0);
            }}
            options={providerList.map((p) => ({ value: p.id, label: p.name }))}
            disabled={busy}
          />
          <ModelPicker
            workspace={workspace}
            provider={provider}
            value={conv.model}
            disabled={busy}
            onChange={(model) => {
              rememberChoice(workspace.id, conv.provider, model);
              patch((c) => ({ ...c, model }), messages.length > 0);
            }}
          />
          <span className="faint small nowrap">
            {preview.loading ? 'reading the tools…' : `${tools.length} tool${tools.length === 1 ? '' : 's'}`}
          </span>
          <div className="grow" />
          {totals.answers > 0 && (
            <span className="faint small nowrap" title="answers, tokens, cost and tool calls of the conversation">
              {fmtInt(totals.tokens)} tokens · {totals.priced > 0 ? fmtCost(totals.cost) : 'no price'} · {totals.calls} call{totals.calls === 1 ? '' : 's'}
              {totals.failed > 0 ? ` (${totals.failed} failed)` : ''}
            </span>
          )}
          <label className="row small nowrap" title="A temporary conversation is never saved">
            <Toggle
              value={temporary}
              onChange={(v) => {
                temporaryRef.current = v;
                setTemporary(v);
                if (!v && convRef.current.messages.length > 0) commit(convRef.current);
              }}
            />
            Temporary
          </label>
          <button className="btn sm icon" title="Export as Markdown" disabled={messages.length === 0} onClick={() => download(`${conv.title || 'conversation'}.md`, 'text/markdown', toMarkdown(conv))}>
            <Icon name="download" />
          </button>
          <button className="btn sm icon" title="Export as JSON" disabled={messages.length === 0} onClick={() => download(`${conv.title || 'conversation'}.json`, 'application/json', JSON.stringify(conv, null, 2))}>
            <Icon name="fileText" />
          </button>
          <button className="btn sm icon" title="Debug" onClick={() => setDebugOpen(true)}>
            <Icon name="terminal" />
          </button>
          <button className="btn sm icon" title="Settings" onClick={() => setSettingsOpen(true)}>
            <Icon name="sliders" />
          </button>
        </div>
        <div className="chat-msgs">
          <div className="inner">
            {messages.length === 0 && (
              <div className="chat-welcome">
                <h3>Test {server ? server.name : 'a server'} with {provider ? provider.name : 'a model'}</h3>
                <p className="muted">The model gets the tools of the server, as a client sees them. Ask what a user would ask.</p>
                {tools.length > 0 && (
                  <div className="row wrap" style={{ justifyContent: 'center', gap: 6, marginTop: 12 }}>
                    {tools.slice(0, 12).map((t) => (
                      <Badge key={t.name}>{t.name}</Badge>
                    ))}
                  </div>
                )}
                <ErrorAlert error={preview.error} />
              </div>
            )}
            {messages.map((m) => {
              if (m.role === 'user')
                return (
                  <div key={m.id} className="msg user">
                    {editing && editing.id === m.id ? (
                      <div className="stack tight" style={{ width: '90%' }}>
                        <TextArea rows={3} value={editing.text} onChange={(text) => setEditing({ ...editing, text })} />
                        <div className="row end">
                          <button className="btn sm" onClick={() => setEditing(null)}>
                            Cancel
                          </button>
                          <button className="btn sm primary" onClick={() => resend(m.id, editing.text)}>
                            Send
                          </button>
                        </div>
                      </div>
                    ) : (
                      <>
                        <div className="bubble">{m.content}</div>
                        {!busy && (
                          <div className="msg-actions">
                            <button className="copy-btn" title="Edit and send again" onClick={() => setEditing({ id: m.id, text: m.content })}>
                              <Icon name="edit" />
                            </button>
                            <button className="copy-btn" title="Delete this message" onClick={() => removeMessage(m.id)}>
                              <Icon name="trash" />
                            </button>
                          </div>
                        )}
                      </>
                    )}
                  </div>
                );
              if (m.role === 'assistant')
                return (
                  <div key={m.id} className={`msg assistant ${m.error ? 'error' : ''}`}>
                    {m.reasoning && (
                      <details className="thinking">
                        <summary>Reasoning</summary>
                        <div className="thinking-body">{m.reasoning}</div>
                      </details>
                    )}
                    {m.stopped && !m.content && <div className="faint small">Stopped.</div>}
                    {m.content && <div className="bubble">{m.error ? m.content : <Markdown text={m.content} />}</div>}
                    {(m.tool_calls || []).map((call) => (
                      <ToolCallCard key={call.id} call={call} message={toolMessages[call.id]} tool={toolOf(call.name)} approval={approval} onApprove={answerApproval} renderApp={renderApp} />
                    ))}
                    <div className="row between">
                      <AnswerMeta meta={m.meta} provider={providerOf(m.meta && m.meta.provider)} />
                      {!busy && (
                        <div className="row" style={{ gap: 4 }}>
                          {m === lastAssistant && (
                            <button className="btn sm ghost" onClick={regenerate}>
                              <Icon name="refresh" />
                              Regenerate
                            </button>
                          )}
                          <button className="btn sm ghost" title={(m.tool_calls || []).length ? 'Delete this answer and the results of its tool calls' : 'Delete this answer'} onClick={() => removeMessage(m.id)}>
                            <Icon name="trash" />
                          </button>
                        </div>
                      )}
                    </div>
                  </div>
                );
              if (m.role === 'tool' && m.by === 'app')
                return (
                  <div key={m.id} className="msg assistant">
                    <ToolCallCard call={{ id: m.id, name: m.name }} message={m} tool={toolOf(m.name)} approval={null} onApprove={() => {}} renderApp={renderApp} />
                    {!busy && (
                      <div className="row end">
                        <button className="btn sm ghost" title="Delete this call of the app" onClick={() => removeMessage(m.id)}>
                          <Icon name="trash" />
                        </button>
                      </div>
                    )}
                  </div>
                );
              return null;
            })}
            {streaming && (
              <div className="msg assistant">
                {streaming.reasoning && (
                  <details className="thinking" open>
                    <summary>Reasoning…</summary>
                    <div className="thinking-body">{streaming.reasoning}</div>
                  </details>
                )}
                <div className="bubble">{streaming.content ? <Markdown text={streaming.content} /> : <span className="faint">…</span>}</div>
              </div>
            )}
            {conv.context && (
              <div className="faint small" title={conv.context}>
                The apps told the model what they show: it reads it with the next message.
              </div>
            )}
            <div ref={bottom} />
          </div>
        </div>
        <div className="chat-input">
          <div className="box">
            {promptMatches.length > 0 && (
              <div className="prompt-menu">
                {promptMatches.map((p) => (
                  <button key={p.name} className="prompt-menu-item" onClick={() => choosePrompt(p)}>
                    <span className="mono">/{p.name}</span>
                    <span className="faint small truncate">{p.title || p.description}</span>
                  </button>
                ))}
              </div>
            )}
            {pickedPrompt && (
              <div className="prompt-args stack tight">
                <div className="row between">
                  <span className="small">
                    <span className="mono">/{pickedPrompt.prompt.name}</span> {pickedPrompt.prompt.title && <span className="faint">{pickedPrompt.prompt.title}</span>}
                  </span>
                  <button className="btn sm ghost" onClick={() => setPickedPrompt(null)} title="Cancel">
                    <Icon name="x" />
                  </button>
                </div>
                <div className="grid cols-2">
                  {pickedPrompt.prompt.arguments.map((a, i) => (
                    <Field key={a.name} label={`${a.name}${a.required ? '' : ' (optional)'}`} hint={a.description}>
                      <TextInput
                        value={pickedPrompt.values[a.name] || ''}
                        autoFocus={i === 0}
                        onChange={(v) => setPickedPrompt({ ...pickedPrompt, values: { ...pickedPrompt.values, [a.name]: v } })}
                      />
                    </Field>
                  ))}
                </div>
                <div className="row end">
                  <button
                    className="btn sm primary"
                    disabled={pickedPrompt.prompt.arguments.some((a) => a.required && !(pickedPrompt.values[a.name] || '').trim())}
                    onClick={() => usePrompt(pickedPrompt.prompt, pickedPrompt.values).catch(toast.error)}
                  >
                    Use the prompt
                  </button>
                </div>
              </div>
            )}
            <TextArea
              rows={2}
              value={input}
              placeholder={
                can('chat:use')
                  ? `Message ${provider ? provider.name : 'the model'}…${serverPrompts.length ? ' (/ for the prompts of the server)' : ''}`
                  : 'You can not use the chat of this workspace'
              }
              disabled={!can('chat:use')}
              onChange={setInput}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && !e.shiftKey) {
                  e.preventDefault();
                  if (promptMatches.length > 0) choosePrompt(promptMatches[0]);
                  else send(input);
                }
                if (e.key === 'Escape' && pickedPrompt) setPickedPrompt(null);
              }}
            />
            <div className="row between">
              <span className="faint small">
                {POLICIES.find((p) => p.value === conv.settings.policy)?.label}
                {conv.settings.as ? ' · as an API key' : ''}
              </span>
              {busy ? (
                <button className="btn sm" onClick={stop}>
                  <Icon name="stop" />
                  Stop
                </button>
              ) : (
                <button className="btn sm primary" disabled={!input.trim() || !conv.server || !conv.provider} onClick={() => send(input)}>
                  <Icon name="send" />
                  Send
                </button>
              )}
            </div>
          </div>
          <div className="disclaimer">The calls of the chat are real calls of the server, audited as the chat of MCP Studio. Its answers are billed to you.</div>
        </div>
      </div>
      <SettingsDrawer
        open={settingsOpen}
        onClose={() => setSettingsOpen(false)}
        conv={conv}
        onChange={(c) => commit(c, c.messages.length > 0)}
        tools={allTools}
        workspace={workspace}
        server={server}
        profiles={profileList}
        onProfiles={profiles.reload}
      />
      <DebugDrawer open={debugOpen} onClose={() => setDebugOpen(false)} conv={conv} />
    </div>
  );
}
