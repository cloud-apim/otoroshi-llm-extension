// How to plug a server of MCP Studio into the usual MCP clients, with an api key (its bearer) or with OAuth2 (the
// client signs the user in with the identity provider of the server by itself).

function headersOf(key) {
  return key ? { Authorization: `Bearer ${key.bearer || '<api key>'}` } : null;
}

export function connectSnippets({ name, url, key, oauth }) {
  const id = (name || 'mcp-server').toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '') || 'mcp-server';
  const headers = oauth ? null : headersOf(key);
  const headerFlag = headers ? ` --header "Authorization: ${headers.Authorization}"` : '';
  const withHeaders = (o) => (headers ? { ...o, headers } : o);
  return [
    {
      id: 'claude-code',
      label: 'Claude Code',
      lang: 'bash',
      code: `claude mcp add --transport http ${id} ${url}${headerFlag}`,
    },
    {
      id: 'claude-desktop',
      label: 'Claude Desktop',
      lang: 'json',
      code: JSON.stringify({ mcpServers: { [id]: withHeaders({ type: 'http', url }) } }, null, 2),
    },
    {
      id: 'cursor',
      label: 'Cursor',
      lang: 'json',
      code: JSON.stringify({ mcpServers: { [id]: withHeaders({ url }) } }, null, 2),
    },
    {
      id: 'vscode',
      label: 'VS Code',
      lang: 'json',
      code: JSON.stringify({ servers: { [id]: withHeaders({ type: 'http', url }) } }, null, 2),
    },
    {
      id: 'inspector',
      label: 'MCP Inspector',
      lang: 'bash',
      code: `npx @modelcontextprotocol/inspector --transport http --server-url ${url}${headers ? ` --header "Authorization: ${headers.Authorization}"` : ''}`,
    },
    {
      id: 'curl',
      label: 'curl',
      lang: 'bash',
      code: `curl -s ${url} \\\n  -H 'Content-Type: application/json' \\\n  -H 'Accept: application/json, text/event-stream' \\\n${headers ? `  -H 'Authorization: ${headers.Authorization}' \\\n` : ''}  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'`,
    },
  ];
}
