#!/usr/bin/env node
// The MCP Studio workspace the documentation screenshots are taken on: "Travel desk", built from functions only (no
// server outside the gateway), with an app, a server assembled from another one, an API key, a publication with a
// next version, and some traffic for the dashboards.
//
//   OTO_CLIENT_ID=… OTO_CLIENT_SECRET=… node documentation/scripts/mcp-studio-docs-workspace.mjs
//   OTO_CLIENT_ID=… OTO_CLIENT_SECRET=… node documentation/scripts/mcp-studio-docs-workspace.mjs --traffic [rounds]   (more calls)
//   OTO_CLIENT_ID=… OTO_CLIENT_SECRET=… node documentation/scripts/mcp-studio-docs-workspace.mjs --content           (its prompts and resources, once more)
//   OTO_CLIENT_ID=… OTO_CLIENT_SECRET=… node documentation/scripts/mcp-studio-docs-workspace.mjs --clean
//
// OTO_API (default http://otoroshi-api.oto.tools:9999) is the admin api, the credentials an admin api key.

const API = process.env.OTO_API || 'http://otoroshi-api.oto.tools:9999';
const STUDIO = `${API}/api/extensions/cloud-apim/extensions/ai-extension/mcp-studio`;
const AUTH = 'Basic ' + Buffer.from(`${process.env.OTO_CLIENT_ID}:${process.env.OTO_CLIENT_SECRET}`).toString('base64');
const NAME = 'Travel desk';

async function api(method, path, body) {
  const res = await fetch(`${STUDIO}${path}`, {
    method,
    headers: { Authorization: AUTH, ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}) },
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  if (!res.ok) throw new Error(`${method} ${path}: ${res.status} ${text}`);
  return text ? JSON.parse(text) : null;
}

const effects = (readOnly, destructive = false, openWorld = false) => ({ readOnlyHint: readOnly, destructiveHint: destructive, openWorldHint: openWorld });

const FUNCTIONS = [
  {
    name: 'get_forecast',
    description: 'The weather forecast of a city for the next days: temperatures, sky and rain. Use it when the user asks about the weather of a place or what to pack.',
    parameters: { city: { type: 'string', description: 'The city, as the user names it' }, days: { type: 'integer', description: 'How many days, 1 to 5' } },
    required: ['city'],
    annotations: effects(true),
    output_schema: { type: 'object', properties: { city: { type: 'string' }, days: { type: 'array' } } },
    code: `exports.tool_call = function (argsStr) {
  var args = JSON.parse(argsStr || '{}');
  var skies = ['Sunny', 'Partly cloudy', 'Cloudy', 'Light rain', 'Sunny'];
  var seed = (args.city || 'paris').length;
  var days = Math.max(1, Math.min(5, args.days || 3));
  var out = [];
  for (var i = 0; i < days; i++) out.push({ day: i, sky: skies[(seed + i) % skies.length], min: 8 + ((seed + i) % 5), max: 16 + ((seed * 3 + i) % 8), rain: ((seed + i) % 4) * 10 });
  return JSON.stringify({ city: args.city, days: out });
};`,
  },
  {
    name: 'find_flights',
    description: 'Flights between two cities on a date, cheapest first, with their times and prices. Searches only: nothing is booked.',
    parameters: { from: { type: 'string', description: 'Departure city' }, to: { type: 'string', description: 'Arrival city' }, date: { type: 'string', description: 'The day, YYYY-MM-DD' } },
    required: ['from', 'to'],
    annotations: effects(true),
    code: `exports.tool_call = function (argsStr) {
  var args = JSON.parse(argsStr || '{}');
  var base = ((args.from || '').length * 37 + (args.to || '').length * 11) % 120;
  return JSON.stringify({ from: args.from, to: args.to, date: args.date || 'tomorrow', flights: [
    { flight: 'TD' + (100 + base), departs: '07:40', arrives: '09:15', price: 89 + base },
    { flight: 'TD' + (200 + base), departs: '12:05', arrives: '13:40', price: 119 + base },
    { flight: 'TD' + (300 + base), departs: '18:30', arrives: '20:05', price: 104 + base }
  ] });
};`,
  },
  {
    name: 'book_hotel',
    description: 'Books a hotel room for the user. It creates a booking: ask the user to confirm the city, the dates and the price first.',
    parameters: { city: { type: 'string' }, nights: { type: 'integer' }, guests: { type: 'integer' } },
    required: ['city', 'nights'],
    annotations: effects(false, false, false),
    code: `exports.tool_call = function (argsStr) {
  var args = JSON.parse(argsStr || '{}');
  return JSON.stringify({ booking_id: 'BK-' + (1000 + (args.city || '').length * 7 + (args.nights || 1)), city: args.city, nights: args.nights, total: 95 * (args.nights || 1) });
};`,
  },
  {
    name: 'cancel_booking',
    description: 'Cancels a booking of the user. It cannot be undone: confirm the booking id with the user first.',
    parameters: { booking_id: { type: 'string' } },
    required: ['booking_id'],
    annotations: effects(false, true, false),
    code: `exports.tool_call = function (argsStr) {
  var args = JSON.parse(argsStr || '{}');
  if (!args.booking_id) throw new Error('booking_id is required');
  return JSON.stringify({ booking_id: args.booking_id, cancelled: true });
};`,
  },
];

const FORECAST_APP = `<!doctype html>
<html>
  <head>
    <meta charset="utf-8" />
    <link rel="stylesheet" href="style.css" />
    <script src="mcp-app-bridge.js"></script>
  </head>
  <body>
    <div class="card">
      <div class="city" id="city">…</div>
      <div class="days" id="days"></div>
    </div>
    <script src="app.js"></script>
  </body>
</html>
`;

const FORECAST_CSS = `body { margin: 0; font-family: system-ui, sans-serif; background: transparent; }
.card { border-radius: 14px; padding: 16px 18px; background: linear-gradient(135deg, #3b82f6, #6366f1); color: white; }
.city { font-size: 18px; font-weight: 600; margin-bottom: 12px; }
.days { display: grid; grid-template-columns: repeat(auto-fit, minmax(90px, 1fr)); gap: 10px; }
.day { background: rgba(255, 255, 255, 0.16); border-radius: 10px; padding: 10px; text-align: center; }
.day .sky { font-size: 26px; }
.day .t { font-weight: 600; margin-top: 4px; }
.day .r { font-size: 12px; opacity: 0.85; }
`;

const FORECAST_JS = `var icons = { 'Sunny': '☀️', 'Partly cloudy': '⛅', 'Cloudy': '☁️', 'Light rain': '🌦️' };
var names = ['Today', 'Tomorrow', 'In 2 days', 'In 3 days', 'In 4 days'];
mcpApp.onToolResult(function (result) {
  var data = mcpApp.structured(result) || {};
  document.getElementById('city').textContent = 'Weather in ' + (data.city || '…');
  document.getElementById('days').innerHTML = (data.days || []).map(function (d) {
    return '<div class="day"><div>' + names[d.day] + '</div><div class="sky">' + (icons[d.sky] || '🌤️') + '</div>' +
      '<div class="t">' + d.min + '° / ' + d.max + '°</div><div class="r">rain ' + d.rain + '%</div></div>';
  }).join('');
});
`;

// the prompts of the workspace, and the prompts and resources the travel assistant offers
const PROMPTS = [
  {
    kind: 'prompt',
    name: 'Trip planner',
    description: 'Plans a trip day by day: flights, a hotel and the weather.',
    text: 'Plan a trip to {{city}} for {{days}} days, leaving from {{from}}. Find the flights first, then a hotel near the center, and tell me what to pack from the weather of each day.',
    served: { name: 'plan_trip', title: 'Plan a trip', arguments: [{ name: 'city', description: 'Where to go', required: true }, { name: 'days', description: 'How many days', required: true }, { name: 'from', description: 'The city you leave from', required: false }] },
  },
  {
    kind: 'template',
    name: 'Booking review',
    description: 'Reviews a booking against the travel policy before it is confirmed.',
    messages: [
      { role: 'system', content: 'You review bookings for the travel desk. Read the travel policy (docs://travel-desk/policy.md) before answering, and say what breaks it.' },
      { role: 'user', content: 'Review the booking @{booking} for @{traveller}: is it within the policy, and is there a cheaper option?' },
    ],
    served: { name: 'review_booking', title: 'Review a booking', arguments: [{ name: 'booking', description: 'The booking number (BK-1031)', required: true }, { name: 'traveller', description: 'Who travels', required: true }] },
  },
];

const POLICY = `# Travel policy

- Flights: economy under 4 hours, premium economy above.
- Hotels: 180 EUR a night at most, 250 EUR in capitals.
- Bookings over 1,500 EUR are approved by a manager first.
- Cancel at least 24 hours ahead: later cancellations are charged.
`;

const LOGO = 'iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAMAAABEpIrGAAAAOVBMVEX///8vb+0xce1vm/P///+cu/ZZjPHP3ft3ofNDfe89eO5NhPBklPKBqPSlwPeRs/YwcO3D1vo5du7AhHDpAAAAAXRSTlMAQObYZgAAAIZJREFUOMu1k0kSgCAMBAmM4L79/7FquaYg5KDm2l0FMwRjvhqKRsFcIcobRIqhCUSK8Y9gHXLCilHIwoYBLwk7BmxaODFC8pIXBsqE8MBAFQkMA3EPDB8h+RG2btquD7vg5SabR8h0Ue4OKTQ5XCEFYZzOkNJjzSAmvN9Jfe31j6N/vTezADotBL5/Ivn6AAAAAElFTkSuQmCC';

function resourcesOf() {
  return [
    { uri: 'docs://travel-desk/policy.md', name: 'policy.md', title: 'Travel policy', description: 'The rules every booking follows: classes, budgets, approvals, cancellations.', mime_type: 'text/markdown', text: POLICY },
    { uri: 'files://travel-desk/logo.png', name: 'logo.png', title: 'Travel desk logo', description: 'The logo, for the cards and the emails of the assistant.', mime_type: 'image/png', blob: LOGO },
    { uri: 'status://travel-desk/booking-service', name: 'booking-service', title: 'Booking service status', description: 'Whether the booking service is up, read live.', mime_type: 'application/json', url: `${API}/health`, url_as: 'text', headers: {}, timeout: 5000 },
  ];
}

async function content(wsId, travelId) {
  const existing = await api('GET', `/workspaces/${wsId}/prompts`);
  const served = [];
  for (const p of PROMPTS) {
    const prompt = existing.find((e) => e.name === p.name) || (await api('POST', `/workspaces/${wsId}/prompts`, { kind: p.kind, name: p.name, description: p.description, ...(p.kind === 'prompt' ? { text: p.text } : { messages: p.messages }) }));
    served.push({ ...p.served, description: p.description, messages: [], ...(p.kind === 'prompt' ? { prompt_ref: prompt.id } : { template_ref: prompt.id }) });
  }
  await api('PUT', `/workspaces/${wsId}/servers/${travelId}`, { prompts: served, resources: resourcesOf(), resource_fetch_allowed_hosts: [new URL(API).hostname.replace(/\./g, '\\.')] });
  return served.length;
}

async function addContent() {
  const all = await api('GET', '/workspaces');
  const ws = all.find((w) => w.name === NAME);
  if (!ws) throw new Error(`no workspace ${NAME}: run the script without --content first`);
  const servers = await api('GET', `/workspaces/${ws.id}/servers`);
  const travel = servers.find((s) => s.slug === 'travel-assistant');
  console.log(`${await content(ws.id, travel.id)} prompts offered, ${resourcesOf().length} resources`);
}

async function clean() {
  const all = await api('GET', '/workspaces');
  for (const ws of all.filter((w) => w.name === NAME)) {
    await api('DELETE', `/workspaces/${ws.id}`);
    console.log(`deleted ${ws.id}`);
  }
}

async function mcp(url, body, headers = {}) {
  const res = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'application/json, text/event-stream', ...headers }, body: JSON.stringify(body) });
  return res.status;
}

// calls as assistants make them: several clients, a few end users and conversations, a few errors
async function traffic(url, rounds) {
  const clients = [
    { 'User-Agent': 'openai-mcp/1.0.0', 'x-openai-subject': 'v1/user-anna', 'x-openai-session': 'conv-anna-1' },
    { 'User-Agent': 'openai-mcp/1.0.0', 'x-openai-subject': 'v1/user-ben', 'x-openai-session': 'conv-ben-1' },
    { 'User-Agent': 'Claude-User/1.0' },
    { 'User-Agent': 'Cursor/1.4' },
  ];
  const calls = [
    { name: 'weather_get_forecast', arguments: { city: 'Lisbon', days: 3 } },
    { name: 'find_flights', arguments: { from: 'Paris', to: 'Lisbon', date: '2026-12-12' } },
    { name: 'weather_get_forecast', arguments: { city: 'Oslo' } },
    { name: 'book_hotel', arguments: { city: 'Lisbon', nights: 3 } },
    { name: 'cancel_booking', arguments: {} },
  ];
  let n = 0;
  for (let i = 0; i < rounds; i++) {
    const headers = clients[i % clients.length];
    await mcp(url, { jsonrpc: '2.0', id: n++, method: 'tools/list' }, headers);
    const c = calls[i % calls.length];
    await mcp(url, { jsonrpc: '2.0', id: n++, method: 'tools/call', params: c }, headers);
  }
  return n;
}

async function seed() {
  const ws = await api('POST', '/workspaces', { name: NAME, description: 'Weather, flights and hotels for the assistants of a travel agency' });
  const info = await api('GET', '/_info');
  const domain = info.config.domain;
  const port = info.config.public_port || '';
  const scheme = info.config.public_scheme;
  // the app of the forecast, linked to its function
  const app = await api('POST', `/workspaces/${ws.id}/apps`, {
    name: 'Forecast card',
    uri: 'ui://travel-desk/forecast.html',
    entry: 'index.html',
    files: { 'index.html': FORECAST_APP, 'style.css': FORECAST_CSS, 'app.js': FORECAST_JS },
    domain: 'https://forecast.travel-desk.example',
    openai_compat: true,
    invoking: 'Looking at the sky…',
    invoked: 'Forecast ready',
    sample: { arguments: { city: 'Lisbon', days: 3 }, result: { content: [], structuredContent: { city: 'Lisbon', days: [{ day: 0, sky: 'Sunny', min: 12, max: 19, rain: 0 }, { day: 1, sky: 'Partly cloudy', min: 11, max: 18, rain: 10 }, { day: 2, sky: 'Light rain', min: 10, max: 16, rain: 40 }] } } },
  });
  const fns = {};
  for (const f of FUNCTIONS) {
    const created = await api('POST', `/workspaces/${ws.id}/functions`, {
      name: f.name,
      description: f.description,
      kind: 'js',
      parameters: f.parameters,
      required: f.required,
      annotations: f.annotations,
      output_schema: f.output_schema || null,
      js: { code: f.code },
      ...(f.name === 'get_forecast' ? { app: app.id } : {}),
    });
    fns[f.name] = created.id;
  }
  // a server of its own for the weather, assembled into the travel assistant as a source
  const weather = await api('POST', `/workspaces/${ws.id}/servers`, { name: 'Weather core', description: 'The forecasts, for the other servers', auth: { mode: 'public' }, functions: [fns.get_forecast] });
  const source = await api('POST', `/workspaces/${ws.id}/sources`, { name: 'Weather core', kind: 'mcp', url: weather.url, transport: 'http' });
  const travel = await api('POST', `/workspaces/${ws.id}/servers`, {
    name: 'Travel assistant',
    description: 'Flights, hotels and the weather of the trip',
    auth: { mode: 'public' },
    chatgpt_compat: true,
    instructions: 'Search before booking. Always confirm a booking or a cancellation with the user, with its price.',
    sources: [{ id: source.id, prefix: 'weather_' }],
    functions: [fns.find_flights, fns.book_hotel, fns.cancel_booking],
    protection: { quotas: { enabled: true, throttling_quota: 50, daily_quota: 50000, monthly_quota: 1000000 }, caller_quotas: { enabled: true, by: 'expression', expression: '${req.headers.x-openai-subject}', throttling_quota: 50, daily_quota: 10000 } },
  });
  await content(ws.id, travel.id);
  // the function app shows through the source too
  await api('PUT', `/workspaces/${ws.id}/servers/${weather.id}`, { app_bindings: [{ app_ref: app.id, tools: ['get_forecast'] }] });
  await api('PUT', `/workspaces/${ws.id}/servers/${travel.id}`, { app_bindings: [{ app_ref: app.id, tools: ['weather_get_forecast'] }] });
  await api('POST', `/workspaces/${ws.id}/apikeys`, { name: 'Travel website', description: 'The assistant of the website', servers: [travel.id, weather.id], scopes: ['bookings'] });
  // its submission sheet, and a next version in review
  const testCase = (description, prompt, tools, expected) => ({ description, user_prompt: prompt, tools_triggered: tools, expected_output: expected });
  await api('PUT', `/workspaces/${ws.id}/servers/${travel.id}/publication`, {
    app: { display_name: 'Travel desk', subtitle: 'Plan and book your trips', description: 'Travel desk finds flights, checks the weather of your destination and books your hotel, asking before anything is booked or cancelled.', category: 'TRAVEL', developer_name: 'Travel desk' },
    links: { website_url: 'https://travel-desk.example', support_url: 'https://travel-desk.example/support', privacy_policy_url: 'https://travel-desk.example/privacy', terms_of_service_url: 'https://travel-desk.example/terms' },
    review: { demo_recording_url: 'https://travel-desk.example/demo.mp4', release_notes: 'First version: flights, hotels and the weather.', reviewer_account: 'reviewer@travel-desk.example' },
    justifications: {
      weather_get_forecast: { read_only: 'It only reads forecasts.', open_world: 'It only reads the forecasts of the publisher.', destructive: 'It changes nothing.' },
      find_flights: { read_only: 'It only searches flights, nothing is booked.', open_world: 'It only reads the flights of the publisher.', destructive: 'It changes nothing.' },
      book_hotel: { read_only: 'It creates a booking for the user, after the user confirms it.', open_world: 'Bookings stay within the systems of the publisher.', destructive: 'It adds a booking, never deletes one.' },
      cancel_booking: { read_only: 'It cancels a booking of the user.', open_world: 'Bookings stay within the systems of the publisher.', destructive: 'Cancelling cannot be undone: the user confirms it first.' },
    },
    test_cases: [
      testCase('Weather of a destination', "What's the weather in Lisbon this weekend?", ['weather_get_forecast'], 'The forecast card of Lisbon for the next days.'),
      testCase('Flights between two cities', 'Find me a flight from Paris to Lisbon on December 12', ['find_flights'], 'Three flights, cheapest first, nothing booked.'),
      testCase('A trip, weather then flights', 'I want to go to Oslo next week, what should I pack and how do I get there from Paris?', ['weather_get_forecast', 'find_flights'], 'The forecast of Oslo, then flights from Paris.'),
      testCase('Booking a hotel', 'Book me a hotel in Lisbon for 3 nights', ['book_hotel'], 'The assistant confirms the city, the nights and the price, then books.'),
      testCase('Cancelling a booking', 'Cancel my booking BK-1031', ['cancel_booking'], 'The assistant asks to confirm, then cancels.'),
    ],
    negative_test_cases: [
      testCase('A question about something else', 'Write me a poem about the sea', [], 'An answer without the app.'),
      testCase('A booking without its details', 'Book something nice', [], 'The assistant asks where and for how long, and books nothing.'),
      testCase('Another app', 'Order me a pizza', [], 'The assistant says Travel desk does not do that.'),
    ],
  });
  await api('POST', `/workspaces/${ws.id}/servers/${travel.id}/publication/_candidate`, {});
  const travelUrl = `${scheme}://travel-assistant.${domain}${port}/mcp`;
  const calls = await traffic(travelUrl.replace('https://', 'http://'), 160);
  console.log(JSON.stringify({ workspace: ws.id, servers: { weather: weather.id, travel: travel.id }, app: app.id, calls }, null, 2));
}

async function moreTraffic(rounds = 160) {
  const all = await api('GET', '/workspaces');
  const ws = all.find((w) => w.name === NAME);
  if (!ws) throw new Error(`no workspace ${NAME}: run the script without --traffic first`);
  const servers = await api('GET', `/workspaces/${ws.id}/servers`);
  const travel = servers.find((s) => s.slug === 'travel-assistant');
  console.log(`${await traffic(travel.url.replace('https://', 'http://'), rounds)} calls`);
}

const arg = process.argv[2];
(arg === '--clean' ? clean() : arg === '--traffic' ? moreTraffic(Number(process.argv[3]) || 160) : arg === '--content' ? addContent() : seed()).catch((e) => {
  console.error(e.message);
  process.exit(1);
});
