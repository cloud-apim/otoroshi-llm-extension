// The system prompt of the test chat of MCP Studio: what the model is told of the server, of the user and of how to
// work with the tools. Nothing here depends on the browser.

export const DEFAULT_SYSTEM_PROMPT = `You are the assistant of a test conversation in MCP Studio, used to check how the MCP server "{server_name}" behaves with a model.
{server_description}

Today is {date}. You talk with {user}.

How to work:
- Use the tools of the server whenever they can answer, rather than your own knowledge. Several calls in a row are fine.
{apps}
- Never make up the result of a tool. If you did not call it, say so.
- When a tool fails, report the error as it is, and say what could get around it (other arguments, another tool).
- Ask before a call that changes something (creates, updates, deletes, sends, pays), unless the user already asked for it.
- Say which tool gave which piece of data.
- Answer in the language of the user, concisely, in markdown.
{instructions}`;

// what the model is told of the tools showing their result in an app: call them first, they are the best answer
export function appsRuleOf(apps) {
  if (!apps || apps.length === 0) return '';
  return `- These tools show their result in an app, an interface the user sees right in the conversation: ${apps.join(', ')}. When one of them can answer, call it first, right away, rather than asking the user what they want or answering in text: its app is the best answer. The user sees what the app shows: do not repeat it, only add what it does not show. Only a call that changes something still waits for the user.`;
}

// the prompt of a conversation, its variables filled (`apps`: the names the model knows the tools with an app by)
export function systemPromptOf(template, { server, instructions, user, apps = [], date = new Date() }) {
  const rule = appsRuleOf(apps);
  const text = (template === null || template === undefined ? DEFAULT_SYSTEM_PROMPT : template)
    // a line of its own goes away with the variable when no tool has an app
    .replace(/^[ \t]*\{apps\}[ \t]*\n/gm, rule ? `${rule}\n` : '')
    .replace(/\{apps\}/g, rule)
    .replace(/\{server_name\}/g, (server && server.name) || 'the server')
    .replace(/\{server_description\}/g, (server && server.description) || '')
    .replace(/\{date\}/g, date.toISOString().substring(0, 10))
    .replace(/\{user\}/g, user || 'a user')
    .replace(/\{instructions\}/g, instructions ? `\nWhat the server says about its use:\n${instructions}` : '');
  return text.replace(/\n{3,}/g, '\n\n').trim();
}
