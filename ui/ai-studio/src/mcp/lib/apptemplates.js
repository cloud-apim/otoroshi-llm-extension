// The templates an MCP App starts from: a few files each (an html entry, a stylesheet, a script), the bridge of the
// studio included by its name (`mcp-app-bridge.js`, put inline by the server), and a sample call to preview it with.

const html = (title, body) => `<!doctype html>
<html>
  <head>
    <meta charset="utf-8" />
    <meta name="viewport" content="width=device-width, initial-scale=1" />
    <title>${title}</title>
    <link rel="stylesheet" href="style.css" />
    <script src="mcp-app-bridge.js"></script>
  </head>
  <body>
${body}
    <script src="app.js"></script>
  </body>
</html>
`;

// light and dark, following the theme the host gives (`data-theme`)
const BASE_CSS = `:root {
  --bg: #ffffff;
  --ink: #1c1b22;
  --muted: #6b6878;
  --line: #e6e4ee;
  --soft: #f6f5fa;
  --accent: #6d4aff;
  font-family: system-ui, -apple-system, 'Segoe UI', sans-serif;
  color-scheme: light;
}
[data-theme='dark'] {
  --bg: #18171d;
  --ink: #f1f0f5;
  --muted: #a3a0b0;
  --line: #2e2c36;
  --soft: #222129;
  --accent: #9d86ff;
  color-scheme: dark;
}
* { box-sizing: border-box; }
html, body { margin: 0; background: transparent; color: var(--ink); font-size: 14px; line-height: 1.45; }
body { padding: 14px; }
.muted { color: var(--muted); }
.empty { color: var(--muted); padding: 18px 0; text-align: center; }
`;

const BLANK = {
  id: 'blank',
  name: 'Blank',
  description: 'The bridge and an empty page: start from scratch.',
  files: {
    'index.html': html('App', '    <main id="app" class="muted">Waiting for the result…</main>'),
    'style.css': BASE_CSS,
    'app.js': `// mcpApp is the bridge with the host: see the "Bridge" panel for what it offers
mcpApp.onToolResult((result) => {
  document.getElementById('app').textContent = mcpApp.text(result) || JSON.stringify(mcpApp.structured(result), null, 2);
});
`,
  },
  sample: {
    arguments: {},
    result: { content: [{ type: 'text', text: 'Hello from the tool' }] },
  },
};

const CARD = {
  id: 'card',
  name: 'Card',
  description: 'The fields of a structured result, as a card.',
  files: {
    'index.html': html('Card', '    <article class="card" id="card"><div class="empty">Waiting for the result…</div></article>'),
    'style.css': `${BASE_CSS}
.card { border: 1px solid var(--line); border-radius: 12px; padding: 16px 18px; background: var(--bg); }
.card h1 { font-size: 16px; margin: 0 0 12px; }
.fields { display: grid; grid-template-columns: max-content 1fr; gap: 8px 16px; margin: 0; }
.fields dt { color: var(--muted); }
.fields dd { margin: 0; font-weight: 500; word-break: break-word; }
`,
    'app.js': `const label = (key) => key.replace(/[_-]+/g, ' ').replace(/^./, (c) => c.toUpperCase());
const show = (value) => (value !== null && typeof value === 'object' ? JSON.stringify(value) : String(value));

mcpApp.onToolResult((result) => {
  const data = mcpApp.structured(result) || {};
  const card = document.getElementById('card');
  card.innerHTML = '';
  const title = document.createElement('h1');
  title.textContent = data.title || data.name || 'Result';
  const fields = document.createElement('dl');
  fields.className = 'fields';
  Object.entries(data)
    .filter(([key]) => key !== 'title' && key !== 'name')
    .forEach(([key, value]) => {
      const dt = document.createElement('dt');
      dt.textContent = label(key);
      const dd = document.createElement('dd');
      dd.textContent = show(value);
      fields.append(dt, dd);
    });
  card.append(title, fields);
});
`,
  },
  sample: {
    arguments: { flight: 'AF123' },
    result: {
      content: [{ type: 'text', text: '{"title":"AF123 Paris → New York","departure":"08:00","arrival":"10:35","gate":"B12","status":"on time"}' }],
      structuredContent: { title: 'AF123 Paris → New York', departure: '08:00', arrival: '10:35', gate: 'B12', status: 'on time' },
    },
  },
};

const TABLE = {
  id: 'table',
  name: 'Table',
  description: 'A list of records, filtered and sorted by column.',
  files: {
    'index.html': html('Table', '    <input id="filter" class="filter" placeholder="Filter" />\n    <div id="table"><div class="empty">Waiting for the result…</div></div>'),
    'style.css': `${BASE_CSS}
.filter { width: 100%; padding: 8px 10px; margin-bottom: 10px; border: 1px solid var(--line); border-radius: 8px; background: var(--bg); color: var(--ink); font: inherit; }
table { width: 100%; border-collapse: collapse; }
th, td { text-align: left; padding: 8px 10px; border-bottom: 1px solid var(--line); }
th { font-size: 12px; text-transform: uppercase; letter-spacing: 0.04em; color: var(--muted); cursor: pointer; user-select: none; }
th.sorted { color: var(--accent); }
tbody tr:hover { background: var(--soft); }
`,
    'app.js': `let rows = [];
let sort = null;

// the first list of the result: the result itself, or one of its fields
function recordsOf(data) {
  if (Array.isArray(data)) return data;
  if (data && typeof data === 'object') return Object.values(data).find(Array.isArray) || [data];
  return [];
}

function render() {
  const q = document.getElementById('filter').value.toLowerCase();
  const columns = [...new Set(rows.flatMap((r) => Object.keys(r || {})))];
  let shown = rows.filter((r) => !q || JSON.stringify(r).toLowerCase().includes(q));
  if (sort) shown = [...shown].sort((a, b) => String(a[sort.col] ?? '').localeCompare(String(b[sort.col] ?? ''), undefined, { numeric: true }) * sort.dir);
  const el = document.getElementById('table');
  if (shown.length === 0) {
    el.innerHTML = '<div class="empty">No record</div>';
    return;
  }
  const table = document.createElement('table');
  const head = table.createTHead().insertRow();
  columns.forEach((col) => {
    const th = document.createElement('th');
    th.textContent = col;
    if (sort && sort.col === col) th.className = 'sorted';
    th.onclick = () => {
      sort = { col, dir: sort && sort.col === col ? -sort.dir : 1 };
      render();
    };
    head.appendChild(th);
  });
  const body = table.createTBody();
  shown.forEach((r) => {
    const tr = body.insertRow();
    columns.forEach((col) => {
      const v = r[col];
      tr.insertCell().textContent = v !== null && typeof v === 'object' ? JSON.stringify(v) : v ?? '';
    });
  });
  el.replaceChildren(table);
}

document.getElementById('filter').addEventListener('input', render);
mcpApp.onToolResult((result) => {
  rows = recordsOf(mcpApp.structured(result));
  render();
});
`,
  },
  sample: {
    arguments: { airport: 'CDG' },
    result: {
      content: [{ type: 'text', text: 'Three departures' }],
      structuredContent: {
        departures: [
          { flight: 'AF123', to: 'New York', time: '08:00', gate: 'B12' },
          { flight: 'AF456', to: 'Tokyo', time: '10:15', gate: 'C4' },
          { flight: 'AF789', to: 'Montréal', time: '13:40', gate: 'A7' },
        ],
      },
    },
  },
};

const CHART = {
  id: 'chart',
  name: 'Chart',
  description: 'Values as horizontal bars, drawn in svg.',
  files: {
    'index.html': html('Chart', '    <h1 id="title">Chart</h1>\n    <div id="chart"><div class="empty">Waiting for the result…</div></div>'),
    'style.css': `${BASE_CSS}
h1 { font-size: 15px; margin: 0 0 12px; }
.bar { fill: var(--accent); }
.label { fill: var(--muted); font-size: 12px; }
.value { fill: var(--ink); font-size: 12px; font-variant-numeric: tabular-nums; }
`,
    'app.js': `// [{label, value}], or {label: value}
function pointsOf(data) {
  const list = Array.isArray(data) ? data : data && Array.isArray(data.points) ? data.points : null;
  if (list) return list.map((p) => ({ label: String(p.label ?? p.name ?? ''), value: Number(p.value) || 0 }));
  return Object.entries(data || {}).filter(([, v]) => typeof v === 'number').map(([label, value]) => ({ label, value }));
}

mcpApp.onToolResult((result) => {
  const data = mcpApp.structured(result);
  const points = pointsOf(data);
  document.getElementById('title').textContent = (data && data.title) || 'Chart';
  const max = Math.max(1, ...points.map((p) => p.value));
  const row = 28;
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('width', '100%');
  svg.setAttribute('height', String(points.length * row));
  points.forEach((p, i) => {
    const y = i * row;
    const label = document.createElementNS(ns, 'text');
    label.setAttribute('x', '0');
    label.setAttribute('y', String(y + 17));
    label.setAttribute('class', 'label');
    label.textContent = p.label;
    const bar = document.createElementNS(ns, 'rect');
    bar.setAttribute('x', '30%');
    bar.setAttribute('y', String(y + 6));
    bar.setAttribute('height', '14');
    bar.setAttribute('rx', '3');
    bar.setAttribute('width', ((p.value / max) * 55).toFixed(2) + '%');
    bar.setAttribute('class', 'bar');
    const value = document.createElementNS(ns, 'text');
    value.setAttribute('x', (30 + (p.value / max) * 55 + 1.5).toFixed(2) + '%');
    value.setAttribute('y', String(y + 17));
    value.setAttribute('class', 'value');
    value.textContent = String(p.value);
    svg.append(label, bar, value);
  });
  document.getElementById('chart').replaceChildren(svg);
});
`,
  },
  sample: {
    arguments: { week: '2026-W48' },
    result: {
      content: [{ type: 'text', text: 'Calls per day' }],
      structuredContent: {
        title: 'Calls per day',
        points: [
          { label: 'Monday', value: 1240 },
          { label: 'Tuesday', value: 1712 },
          { label: 'Wednesday', value: 1480 },
          { label: 'Thursday', value: 1935 },
          { label: 'Friday', value: 1102 },
        ],
      },
    },
  },
};

const ACTIONS = {
  id: 'actions',
  name: 'Actions',
  description: 'Buttons that call other tools of the server and talk to the conversation.',
  files: {
    'index.html': html(
      'Actions',
      `    <div class="row">
      <input id="arg" placeholder="Argument" />
      <button id="call">Call a tool</button>
      <button id="say" class="ghost">Tell the conversation</button>
    </div>
    <pre id="out" class="muted">The result of the call shows here.</pre>`
    ),
    'style.css': `${BASE_CSS}
.row { display: flex; gap: 8px; }
input { flex: 1; padding: 8px 10px; border: 1px solid var(--line); border-radius: 8px; background: var(--bg); color: var(--ink); font: inherit; }
button { padding: 8px 12px; border: 0; border-radius: 8px; background: var(--accent); color: #fff; font: inherit; cursor: pointer; }
button.ghost { background: var(--soft); color: var(--ink); }
pre { white-space: pre-wrap; background: var(--soft); border-radius: 8px; padding: 10px 12px; margin: 12px 0 0; }
`,
    'app.js': `// the tool this app calls: one of the tools of the server that shows it
const TOOL = 'my_tool';

document.getElementById('call').onclick = async () => {
  const out = document.getElementById('out');
  out.textContent = 'Calling ' + TOOL + '…';
  try {
    const result = await mcpApp.callTool(TOOL, { value: document.getElementById('arg').value });
    out.textContent = mcpApp.text(result) || JSON.stringify(result, null, 2);
  } catch (e) {
    out.textContent = e.message;
  }
};

document.getElementById('say').onclick = () => mcpApp.sendMessage('Here is what I picked: ' + document.getElementById('arg').value);

mcpApp.onToolInput((args) => {
  document.getElementById('arg').value = args.value || '';
});
`,
  },
  sample: {
    arguments: { value: 'hello' },
    result: { content: [{ type: 'text', text: 'ready' }] },
  },
};

export const APP_TEMPLATES = [BLANK, CARD, TABLE, CHART, ACTIONS];

// what the bridge offers an app, as the studio shows it next to the editor
export const BRIDGE_API = [
  ['mcpApp.onToolInput(args => …)', 'the arguments of the call the app shows'],
  ['mcpApp.onToolResult(result => …)', 'its result: content, structuredContent, isError'],
  ['mcpApp.structured(result)', 'the structured content of a result, or its text parsed as json'],
  ['mcpApp.text(result)', 'the text of a result'],
  ['mcpApp.callTool(name, args)', 'calls a tool of the server, through the host'],
  ['mcpApp.readResource(uri)', 'reads a resource of the server'],
  ['mcpApp.sendMessage(text)', 'posts a message in the conversation, as the user'],
  ['mcpApp.updateModelContext(content)', 'tells the model what the app shows'],
  ['mcpApp.openLink(url)', 'asks the host to open a link'],
  ['mcpApp.requestDisplayMode(mode)', "'inline' or 'fullscreen'"],
  ['mcpApp.onHostContextChanged(ctx => …)', 'the theme, the locale, the display mode change'],
];
