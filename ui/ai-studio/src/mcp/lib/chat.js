// The test chat of MCP Studio: the studio is the MCP host. A model of the extension is asked for an answer with the
// tools of a server as client tools, the tool calls it answers with are run through the playground of the server,
// and it is asked again, until it answers without a tool call. Nothing here depends on react.

import { gatewayError, studioHeaders } from '../../lib/api';

export const CHAT_API = '/extensions/cloud-apim/extensions/ai-extension/mcp-studio';

export const POLICIES = [
  { value: 'ask_unless_readonly', label: 'Ask, except for read-only tools' },
  { value: 'ask', label: 'Always ask' },
  { value: 'auto', label: 'Run every call' },
];

export const DEFAULT_CHAT_SETTINGS = {
  system: null, // null: the default prompt of the studio
  temperature: null,
  max_tokens: null,
  reasoning_effort: '',
  policy: 'ask_unless_readonly',
  max_steps: 10,
  as: null,
  disabled_tools: [],
  // the tool calls carry what ChatGPT says of its calls: the end user (anonymized), the conversation, the locale
  client_hints: true,
};

// what ChatGPT puts in the `_meta` of its tool calls, for the conversation of the chat
// an anonymized id of the user, the way ChatGPT names its users: sha-256 where the page may use it (https), else a
// 64 bits FNV-1a of the email (plain http pages have no crypto.subtle)
async function anonymized(text) {
  try {
    if (window.crypto && window.crypto.subtle) {
      const digest = await window.crypto.subtle.digest('SHA-256', new TextEncoder().encode(text));
      return Array.from(new Uint8Array(digest)).slice(0, 12).map((b) => b.toString(16).padStart(2, '0')).join('');
    }
  } catch (e) {}
  let h1 = 0x811c9dc5;
  let h2 = 0x01000193;
  for (let i = 0; i < text.length; i++) {
    h1 = Math.imul(h1 ^ text.charCodeAt(i), 0x01000193) >>> 0;
    h2 = Math.imul(h2 ^ text.charCodeAt(text.length - 1 - i), 0x811c9dc5) >>> 0;
  }
  return h1.toString(16).padStart(8, '0') + h2.toString(16).padStart(8, '0');
}

export async function chatgptHints(conversationId, email) {
  const subject = `v1/${await anonymized(email || 'studio')}`;
  return { 'openai/subject': subject, 'openai/session': `v1/${conversationId}`, 'openai/locale': navigator.language || 'en-US', 'openai/userAgent': 'MCP Studio test chat' };
}

export const DEFAULT_SYSTEM_PROMPT = `You are the assistant of a test conversation in MCP Studio, used to check how the MCP server "{server_name}" behaves with a model.
{server_description}

Today is {date}. You talk with {user}.

How to work:
- Use the tools of the server whenever they can answer, rather than your own knowledge. Several calls in a row are fine.
- Never make up the result of a tool. If you did not call it, say so.
- When a tool fails, report the error as it is, and say what could get around it (other arguments, another tool).
- Ask before a call that changes something (creates, updates, deletes, sends, pays), unless the user already asked for it.
- Say which tool gave which piece of data.
- Answer in the language of the user, concisely, in markdown.
{instructions}`;

// the prompt of a conversation, its variables filled
export function systemPromptOf(template, { server, instructions, user, date = new Date() }) {
  const text = (template === null || template === undefined ? DEFAULT_SYSTEM_PROMPT : template)
    .replace(/\{server_name\}/g, (server && server.name) || 'the server')
    .replace(/\{server_description\}/g, (server && server.description) || '')
    .replace(/\{date\}/g, date.toISOString().substring(0, 10))
    .replace(/\{user\}/g, user || 'a user')
    .replace(/\{instructions\}/g, instructions ? `\nWhat the server says about its use:\n${instructions}` : '');
  return text.replace(/\n{3,}/g, '\n\n').trim();
}

// the names a model accepts for a function, and back
const FUNCTION_NAME = /^[a-zA-Z0-9_-]{1,64}$/;
export function functionNames(tools) {
  const toModel = {};
  const fromModel = {};
  tools.forEach((t) => {
    let name = FUNCTION_NAME.test(t.name) ? t.name : t.name.replace(/[^a-zA-Z0-9_-]/g, '_').substring(0, 64);
    let i = 2;
    while (fromModel[name] && fromModel[name] !== t.name) name = `${name.substring(0, 60)}_${i++}`;
    toModel[t.name] = name;
    fromModel[name] = t.name;
  });
  return { toModel, fromModel };
}

// the tools of the server as the client tools of a chat completion request
export function functionTools(tools, names) {
  return tools.map((t) => ({
    type: 'function',
    function: {
      name: names.toModel[t.name],
      description: [t.title, t.description].filter(Boolean).join(': ') || t.name,
      parameters: t.inputSchema && t.inputSchema.type ? t.inputSchema : { type: 'object', properties: {} },
    },
  }));
}

// whether a call of a tool needs the go of the user first
export function needsApproval(policy, tool) {
  if (policy === 'auto') return false;
  if (policy === 'ask') return true;
  return !(tool && tool.annotations && tool.annotations.readOnlyHint === true);
}

// what the model reads of the result of a tool call: its text, else its structured content, else its json
export function resultForModel(envelope) {
  if (!envelope) return 'no result';
  if (envelope.error) return `JSON-RPC error ${envelope.error.code}: ${envelope.error.message}`;
  const result = envelope.result || {};
  const text = (result.content || [])
    .map((c) => (c.type === 'text' ? c.text : c.type === 'image' ? '[an image]' : c.type === 'resource' ? `[resource ${c.resource && c.resource.uri}]` : `[${c.type}]`))
    .join('\n');
  const body = text || (result.structuredContent ? JSON.stringify(result.structuredContent) : JSON.stringify(result));
  return result.isError ? `The tool failed: ${body}` : body;
}

/**
 * The messages of a conversation as the model reads them: the user messages, the answers with their tool calls, and
 * the results of these calls. The calls an app made itself are not, the model never asked for them: what the apps
 * want it to know comes as the context of the next call.
 */
export function historyFor(messages, names, context) {
  const out = [];
  messages.forEach((m) => {
    if (m.role === 'user') out.push({ role: 'user', content: m.content });
    else if (m.role === 'assistant' && !m.error) {
      const calls = (m.tool_calls || []).map((c) => ({ id: c.id, type: 'function', function: { name: names.toModel[c.name] || c.name, arguments: c.arguments || '{}' } }));
      out.push({ role: 'assistant', content: m.content || '', ...(calls.length > 0 ? { tool_calls: calls } : {}) });
    } else if (m.role === 'tool' && m.by !== 'app') out.push({ role: 'tool', tool_call_id: m.tool_call_id, content: m.content });
  });
  // an answer cut before its calls were answered: the model gets them answered, it refuses a dangling call
  const answered = new Set(out.filter((m) => m.role === 'tool').map((m) => m.tool_call_id));
  const fixed = [];
  out.forEach((m) => {
    fixed.push(m);
    if (m.role === 'assistant' && m.tool_calls) {
      m.tool_calls.filter((c) => !answered.has(c.id)).forEach((c) => fixed.push({ role: 'tool', tool_call_id: c.id, content: 'The call was not made: the user stopped the conversation.' }));
    }
  });
  if (context) fixed.push({ role: 'user', content: `(What the apps of the conversation show: ${context})` });
  return fixed;
}

/**
 * A completion of the chat, streamed: the text and the reasoning as they come (`onDelta`), then the whole answer
 * with its tool calls (merged from their pieces), its usage, its cost, how long it took and its first token.
 */
export async function streamCompletion({ wsId, body, signal, onDelta }) {
  const started = Date.now();
  const res = await fetch(`${CHAT_API}/workspaces/${encodeURIComponent(wsId)}/chat/completions`, {
    method: 'POST',
    credentials: 'include',
    signal,
    headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream', ...studioHeaders() },
    body: JSON.stringify(body),
  });
  if (!res.ok) throw gatewayError(await res.text(), res.status, res.statusText);
  const requestId = res.headers.get('X-Request-Id');
  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let content = '';
  let reasoning = '';
  let usage = null;
  let costs = null;
  let model = null;
  let finishReason = null;
  let firstTokenAt = null;
  const calls = [];
  const chunks = [];
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    let idx;
    while ((idx = buffer.indexOf('\n')) > -1) {
      const line = buffer.substring(0, idx).trim();
      buffer = buffer.substring(idx + 1);
      if (!line.startsWith('data:')) continue;
      const data = line.substring(5).trim();
      if (!data || data === '[DONE]') continue;
      let chunk;
      try {
        chunk = JSON.parse(data);
      } catch (e) {
        continue;
      }
      chunks.push(chunk);
      if (chunk.error) throw new Error(chunk.error.message || JSON.stringify(chunk.error));
      if (chunk.usage) usage = chunk.usage;
      if (chunk.costs) costs = chunk.costs;
      if (chunk.model) model = chunk.model;
      const choice = chunk.choices && chunk.choices[0];
      if (!choice) continue;
      if (choice.finish_reason) finishReason = choice.finish_reason;
      const delta = choice.delta || {};
      const thinking = delta.reasoning_content || delta.reasoning;
      if (delta.content || thinking || delta.tool_calls) {
        if (!firstTokenAt) firstTokenAt = Date.now();
      }
      if (delta.content) content += delta.content;
      if (typeof thinking === 'string') reasoning += thinking;
      (delta.tool_calls || []).forEach((piece, i) => {
        const at = piece.index !== undefined ? piece.index : i;
        const call = calls[at] || (calls[at] = { id: null, name: '', arguments: '' });
        if (piece.id) call.id = piece.id;
        if (piece.function && piece.function.name) call.name += piece.function.name;
        if (piece.function && piece.function.arguments) call.arguments += piece.function.arguments;
      });
      if (delta.content || thinking) onDelta && onDelta(content, reasoning);
    }
  }
  const toolCalls = calls.filter(Boolean).map((c, i) => ({ id: c.id || `call_${Date.now()}_${i}`, name: c.name, arguments: c.arguments || '{}' }));
  return { content, reasoning, toolCalls, usage, costs, model, finishReason, requestId, duration: Date.now() - started, ttft: firstTokenAt ? firstTokenAt - started : null, chunks };
}

// the provider and the model last used in the chat of a workspace, from this browser: what a new conversation starts on
const choiceKey = (wsId) => `mcp-studio:chat:last:${wsId}`;
export function lastChoice(wsId) {
  try {
    return JSON.parse(window.localStorage.getItem(choiceKey(wsId)) || 'null');
  } catch (e) {
    return null;
  }
}
export function rememberChoice(wsId, provider, model) {
  try {
    window.localStorage.setItem(choiceKey(wsId), JSON.stringify({ provider: provider || null, model: model || null }));
  } catch (e) {}
}

// what a test profile sets on a conversation, and the settings it is compared with
export const PROFILE_SETTINGS = ['system', 'temperature', 'max_tokens', 'reasoning_effort', 'policy', 'max_steps', 'as', 'client_hints', 'disabled_tools'];

/** a conversation as a profile sets it: its model, its settings, its server when the profile names one */
export function withProfile(conv, profile) {
  const settings = { ...DEFAULT_CHAT_SETTINGS };
  PROFILE_SETTINGS.forEach((k) => {
    if (profile[k] !== undefined) settings[k] = profile[k];
  });
  if (settings.reasoning_effort === null) settings.reasoning_effort = '';
  if (!Array.isArray(settings.disabled_tools)) settings.disabled_tools = [];
  return {
    ...conv,
    profile: profile.id,
    provider: profile.provider || conv.provider,
    model: profile.model || null,
    server: profile.server || conv.server,
    settings: { ...conv.settings, ...settings },
  };
}

/** the profile a conversation started from, and whether it was changed since */
export function profileDiffers(conv, profile) {
  if (!profile) return false;
  const norm = (v) => (v === undefined || v === '' ? null : v);
  if (profile.provider && profile.provider !== conv.provider) return true;
  if (norm(profile.model) !== norm(conv.model)) return true;
  return PROFILE_SETTINGS.some((k) => JSON.stringify(norm(profile[k] ?? DEFAULT_CHAT_SETTINGS[k])) !== JSON.stringify(norm(conv.settings[k])));
}

/** the profile of a conversation, made of what it is now */
export function profileOf(conv) {
  const out = { provider: conv.provider || null, model: conv.model || null };
  PROFILE_SETTINGS.forEach((k) => {
    out[k] = conv.settings[k] === undefined ? DEFAULT_CHAT_SETTINGS[k] : conv.settings[k];
  });
  return out;
}

export const chatApi = {
  models: (wsId) => request('GET', `/workspaces/${encodeURIComponent(wsId)}/chat/models`),
  providerModels: (wsId, pid) => request('GET', `/workspaces/${encodeURIComponent(wsId)}/chat/models/${encodeURIComponent(pid)}`),
  list: (wsId) => request('GET', `/workspaces/${encodeURIComponent(wsId)}/chat/conversations`),
  get: (wsId, cid) => request('GET', `/workspaces/${encodeURIComponent(wsId)}/chat/conversations/${encodeURIComponent(cid)}`),
  save: (wsId, conversation) => request('PUT', `/workspaces/${encodeURIComponent(wsId)}/chat/conversations/${encodeURIComponent(conversation.id)}`, conversation),
  remove: (wsId, cid) => request('DELETE', `/workspaces/${encodeURIComponent(wsId)}/chat/conversations/${encodeURIComponent(cid)}`),
};

async function request(method, path, body) {
  const res = await fetch(`${CHAT_API}${path}`, {
    method,
    credentials: 'include',
    headers: { Accept: 'application/json', ...(body ? { 'Content-Type': 'application/json' } : {}), ...studioHeaders() },
    body: body ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  if (!res.ok) throw gatewayError(text, res.status, res.statusText);
  return text ? JSON.parse(text) : null;
}

export const newId = (prefix) => `${prefix}_${Date.now().toString(36)}${Math.random().toString(36).substring(2, 8)}`;

// a title from the first message of the user
export function titleOf(text) {
  const line = (text || '').split('\n').find((l) => l.trim()) || 'New conversation';
  return line.trim().length > 60 ? `${line.trim().substring(0, 57)}…` : line.trim();
}

// what a conversation cost and took, from its answers and its tool calls
export function totalsOf(messages) {
  const t = { answers: 0, tokens: 0, cost: 0, priced: 0, calls: 0, callsMs: 0, failed: 0 };
  (messages || []).forEach((m) => {
    if (m.role === 'assistant' && m.meta) {
      t.answers++;
      t.tokens += (m.meta.usage && m.meta.usage.total_tokens) || 0;
      const cost = m.meta.costs && m.meta.costs.total_cost;
      if (cost !== null && cost !== undefined && !Number.isNaN(Number(cost))) {
        t.cost += Number(cost);
        t.priced++;
      }
    }
    if (m.role === 'tool') {
      t.calls++;
      t.callsMs += m.duration_ms || 0;
      if (m.failed) t.failed++;
    }
  });
  return t;
}

export function toMarkdown(conversation) {
  const lines = [`# ${conversation.title || 'Conversation'}`, ''];
  (conversation.messages || []).forEach((m) => {
    if (m.role === 'user') lines.push(`**User**\n\n${m.content}\n`);
    else if (m.role === 'assistant') {
      if (m.content) lines.push(`**Assistant**\n\n${m.content}\n`);
      (m.tool_calls || []).forEach((c) => lines.push(`> calls \`${c.name}\` with \`${c.arguments}\``));
      if ((m.tool_calls || []).length) lines.push('');
    } else if (m.role === 'tool') lines.push(`> \`${m.name}\` ${m.failed ? 'failed' : 'answered'}${m.by === 'app' ? ' (called by its app)' : ''}:\n> ${String(m.content || '').substring(0, 2000).replace(/\n/g, '\n> ')}\n`);
  });
  return lines.join('\n');
}
