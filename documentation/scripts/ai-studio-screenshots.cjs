/*
 * Captures the AI Studio screenshots of the documentation (documentation/static/img/ai-studio-*.png).
 *
 * Full-page, 1393px wide, dark theme, from a running Otoroshi with the extension installed and a
 * workspace that has some traffic. The backoffice credentials are read from the environment and only
 * used to open a session:
 *
 *   OTO_USER=... OTO_PASSWORD=... \
 *   PLAYWRIGHT_MODULE=/path/to/node_modules/playwright \
 *   node documentation/scripts/ai-studio-screenshots.cjs
 *
 * Optional: OTO_URL (default http://otoroshi.oto.tools:9999), WS_ID (the workspace to shoot),
 * PROFILE_EMAIL (the user whose profile is captured), SESSION_ID (the session whose call is shown in
 * the log details, the most recent call of the log when it has none), CHAT_TITLE and COMPARE_TITLE (a
 * part of the title of the conversation shown in the chat, and of the comparison shown side by side, the
 * most recent ones otherwise), OTO_TENANT (default `default`), ONLY=overview,logs (a subset),
 * PLAYGROUND_PROMPT (the prompt of the playground shot, empty to capture the form without running it),
 * PLAYGROUND_MODEL (the model that playground tries, an image model of the workspace otherwise),
 * DECISION_STATE (the state of the decision playground shot, empty to capture the form without running
 * it), DECISION_MODEL (the decision model that playground tries, the first one of the workspace otherwise),
 * EDIT_PROMPT (what the image edit shot asks to change), EDIT_MODEL (the model that edits, the first image
 * model of the workspace that can otherwise), RESPONSES_PROMPT and RESPONSES_MODEL (the input of the Responses
 * playground shot, and the model it asks, the first model of the workspace only served on that API otherwise),
 * MCP_TOOL and MCP_ARGS (the tool the MCP playground shot calls and its JSON arguments, the first tool with the
 * arguments written from its schema otherwise).
 *
 * The chat shots show conversations of the signed-in user: have a plain conversation and a comparison of
 * two or three models in the workspace before running the script.
 *
 * Note: the `models-playground` shot runs the playground it opens, so the provider bills that one image.
 * The `models-image-edit` shot draws an image, then edits it: two images billed. The `models-responses` shot
 * asks one question, and the `mcp-playground` one calls one tool.
 * The `models-decision` shot does the same with a decision model: one call, a few hundred input tokens.
 * It needs a provider with the Decision capability in the workspace.
 */
const path = require('path');

// the documentation has no dependency of its own on playwright: any install will do
function loadPlaywright() {
  const candidates = [process.env.PLAYWRIGHT_MODULE, 'playwright'].filter(Boolean);
  for (const candidate of candidates) {
    try {
      return require(candidate);
    } catch (e) {
      // next one
    }
  }
  console.error(
    'playwright not found. Set PLAYWRIGHT_MODULE to an installed copy, on the same command line as node, e.g.\n' +
      '  PLAYWRIGHT_MODULE=/path/to/node_modules/playwright node documentation/scripts/ai-studio-screenshots.cjs'
  );
  process.exit(1);
}

const BASE = process.env.OTO_URL || 'http://otoroshi.oto.tools:9999';
const WS = process.env.WS_ID || 'v4e46mctfxxw';
const PROFILE_EMAIL = process.env.PROFILE_EMAIL || 'admin@otoroshi.io';
const SESSION = process.env.SESSION_ID || 'support-conversation-1';
const TENANT = process.env.OTO_TENANT || 'default';
const OUT = path.resolve(__dirname, '../static/img');
const WIDTH = 1393;
const HEIGHT = 911;
const ONLY = (process.env.ONLY || '').split(',').map((s) => s.trim()).filter(Boolean);
const PLAYGROUND_PROMPT = process.env.PLAYGROUND_PROMPT === undefined ? 'A red panda coding on a laptop, watercolor' : process.env.PLAYGROUND_PROMPT;

const EDIT_PROMPT = process.env.EDIT_PROMPT || 'Turn the sky in the window into a pink sunset, keep everything else as it is';
const RESPONSES_PROMPT = process.env.RESPONSES_PROMPT || 'Write a JavaScript function that checks whether a string is a palindrome. Code only.';

const DECISION_STATE =
  process.env.DECISION_STATE === undefined
    ? 'Our payment page returns an error since this morning. We are an enterprise customer and we lose orders every minute.'
    : process.env.DECISION_STATE;

const studio = (p) => `${BASE}/extensions/cloud-apim/ai-studio${p}`;
const ws = (p) => studio(`/workspaces/${WS}${p}`);

// the saved preference of the user wins over the color scheme: pin the theme of the docs on every load
const goTo = async (page, url) => {
  await page.goto(url, { waitUntil: 'domcontentloaded' });
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
  await settle(page);
};

const clickFirst = (selector) => async (page) => {
  await page.locator(selector).first().click();
  await page.waitForTimeout(1200);
};

const clickAll = (selector) => async (page) => {
  for (const button of await page.locator(selector).all()) {
    await button.click();
  }
  await page.waitForTimeout(1200);
};

// a workspace on self-hosted models spends nothing: the views opening on the spend show token volumes instead
const showTokens = '.segmented button:text-is("Tokens")';

// Opens the most recent conversation of the user that is a comparison (or not), or the first one whose
// title contains `title`. The rooms of the chat are listed in the order of the api, so the conversation
// is clicked by its position: titles often repeat.
const openConversation = ({ compare, title }) => async (page) => {
  const api = `${BASE}/extensions/cloud-apim/extensions/ai-extension/studio/workspaces/${WS}/conversations`;
  const headers = { Accept: 'application/json', 'Otoroshi-Tenant': TENANT };
  const res = await page.request.get(api, { headers });
  if (!res.ok()) throw new Error(`cannot list the conversations: HTTP ${res.status()}`);
  const rooms = await res.json();
  let index = -1;
  for (let i = 0; i < rooms.length && index < 0; i++) {
    if (title && !(rooms[i].title || '').toLowerCase().includes(title.toLowerCase())) continue;
    const conversation = await (await page.request.get(`${api}/${encodeURIComponent(rooms[i].id)}`, { headers })).json();
    const hasAnswer = (conversation.messages || []).some((m) => m.role === 'assistant');
    if (hasAnswer && !!conversation.compare === compare) index = i;
  }
  if (index < 0) {
    throw new Error(`no ${compare ? 'comparison' : 'plain conversation'} with an answer${title ? ` titled "${title}"` : ''} in the chat of the user`);
  }
  await page.locator('.room').nth(index).click();
  await page.waitForTimeout(1500);
};

const sortModels = (value) => async (page) => {
  await page.locator('select[aria-label="Sort models"]').selectOption(value);
  await page.waitForTimeout(800);
};

const steps = (...fns) => async (page) => {
  for (const fn of fns) await fn(page);
};

// The playground of a model that does not chat, run so the shot shows what comes back rather than an
// empty form — that one image is billed by the provider. An image model makes the best picture, any other
// playground does when the workspace has none, and `PLAYGROUND_PROMPT=''` captures the form without running.
const openPlayground = async (page) => {
  const image = page.locator('.filters .check.facet:has(span.grow:text-is("Image")) input');
  const wanted = process.env.PLAYGROUND_MODEL;
  if (wanted) {
    await page.locator('.filters input.search').fill(wanted);
    await page.waitForTimeout(800);
  } else if (await image.count()) {
    await image.check();
    await page.waitForTimeout(800);
  }
  let button = page.locator('.model-card button:has-text("Playground")').first();
  // nothing to try under that filter: any other playground of the workspace makes the point
  if ((await button.count()) === 0) {
    await page.locator('.filters input.search').fill('');
    if (await image.count()) await image.uncheck();
    await page.waitForTimeout(800);
    button = page.locator('.model-card button:has-text("Playground")').first();
  }
  await button.click();
  await page.waitForTimeout(900);
  const prompt = page.locator('.drawer .playground textarea');
  // a playground that takes a file rather than a prompt is captured as it is
  if (!PLAYGROUND_PROMPT || (await prompt.count()) === 0) return;
  await prompt.fill(PLAYGROUND_PROMPT);
  await page.locator('.drawer .playground button.primary').click();
  await page
    .locator('.drawer .playground-result')
    .waitFor({ timeout: 180000 })
    .catch(() => console.warn('  the playground did not answer, capturing the form'));
  await page.waitForTimeout(800);
};

// The image edit playground of a model that can edit: it draws an image from PLAYGROUND_PROMPT, takes it back
// with "Edit this image" and asks for EDIT_PROMPT, so the shot shows the picture sent, what to change, and the
// picture that comes back. Two images are billed by the provider.
const openImageEditPlayground = async (page) => {
  const wanted = process.env.EDIT_MODEL;
  if (wanted) {
    await page.locator('.filters input.search').fill(wanted);
  } else {
    const edits = page.locator('.filters .check.facet:has(span.grow:text-is("Image edition")) input');
    if ((await edits.count()) === 0) throw new Error('no model of this workspace edits images: turn the Image capability on for an OpenAI or OpenRouter provider');
    await edits.check();
  }
  await page.waitForTimeout(800);
  await page.locator('.model-card button:has-text("Playground")').first().click();
  await page.waitForTimeout(900);
  const drawer = page.locator('.drawer .playground');
  await drawer.locator('.segmented button:text-is("Image")').click();
  await drawer.locator('textarea').fill(PLAYGROUND_PROMPT || 'A red panda sitting on a wooden desk next to a laptop, flat illustration, blue sky in the window');
  await drawer.locator('button.primary').click();
  await drawer.locator('.playground-result button:has-text("Edit this image")').waitFor({ timeout: 180000 });
  await drawer.locator('.playground-result button:has-text("Edit this image")').first().click();
  await drawer.locator('.edit-image img').first().waitFor({ timeout: 10000 });
  await drawer.locator('textarea').fill(EDIT_PROMPT);
  await drawer.locator('button.primary').click();
  await drawer
    .locator('.playground-result')
    .waitFor({ timeout: 180000 })
    .catch(() => console.warn('  the model did not edit the image, capturing the form'));
  await page.waitForTimeout(800);
};

// The Responses playground of a model only served on that API (a codex or a pro model of OpenAI), which has a
// playground rather than a chat: one input, one answer billed by the provider
const openResponsesPlayground = async (page) => {
  const wanted = process.env.RESPONSES_MODEL;
  if (wanted) {
    await page.locator('.filters input.search').fill(wanted);
  } else {
    const responses = page.locator('.filters .check.facet:has(span.grow:text-is("Responses")) input');
    if ((await responses.count()) === 0) throw new Error('no model of this workspace is served on the Responses API');
    await responses.check();
  }
  await page.waitForTimeout(800);
  // a model that chats has a Chat button: the first Playground one is a model only served on that API
  await page.locator('.model-card button:has-text("Playground")').first().click();
  await page.waitForTimeout(900);
  const drawer = page.locator('.drawer .playground');
  await drawer.locator('textarea').fill(RESPONSES_PROMPT);
  await drawer.locator('button.primary').click();
  await drawer
    .locator('.playground-result')
    .waitFor({ timeout: 180000 })
    .catch(() => console.warn('  the model did not answer, capturing the form'));
  await page.waitForTimeout(800);
};

// The MCP playground of the workspace: one tool called with its arguments, and what it answers. The workspace
// needs an MCP server exposing at least one tool
const callMcpTool = async (page) => {
  const card = page.locator('.card:has(h2:text-is("Playground"))');
  await card.locator('select').waitFor({ timeout: 30000 });
  if (process.env.MCP_TOOL) await card.locator('select').selectOption(process.env.MCP_TOOL);
  if (process.env.MCP_ARGS) await card.locator('textarea').fill(process.env.MCP_ARGS);
  await card.locator('button.primary').click();
  await card
    .locator('.playground-result')
    .waitFor({ timeout: 60000 })
    .catch(() => console.warn('  the tool did not answer, capturing the form'));
  await page.waitForTimeout(500);
};

// The playground of a decision model: a state, the three kinds of questions the form opens on, and the
// probability of each of their outcomes — that one decision is billed by the provider. The answers sit
// under the questions: the shot is taken in a taller viewport and framed on the playground itself, so the
// state, the questions and the answers are all in the picture.
const openDecisionPlayground = async (page) => {
  const wanted = process.env.DECISION_MODEL;
  if (wanted) {
    await page.locator('.filters input.search').fill(wanted);
  } else {
    const decision = page.locator('.filters .check.facet:has(span.grow:text-is("Decision")) input');
    if ((await decision.count()) === 0) throw new Error('no decision model in this workspace: connect a provider with the Decision capability');
    await decision.check();
  }
  await page.waitForTimeout(800);
  await page.locator('.model-card button:has-text("Playground")').first().click();
  await page.waitForTimeout(900);
  if (!DECISION_STATE) return;
  await page.locator('.drawer .playground textarea').first().fill(DECISION_STATE);
  await page.locator('.drawer .playground button.primary').click();
  const result = page.locator('.drawer .playground-result');
  await result.waitFor({ timeout: 60000 }).catch(() => console.warn('  the decision model did not answer, capturing the form'));
  if (await result.count()) await result.scrollIntoViewIfNeeded();
  await page.waitForTimeout(800);
};

// The details of one call: the session of SESSION_ID when the period still holds it, the most recent call
// of the log otherwise — a demo conversation ages out of the log long before the log itself.
const openLogCall = async (page) => {
  const rows = () => page.locator('tr.clickable');
  for (const url of [null, ws('/logs?period=24h'), ws('/logs?period=7d')]) {
    if (url) await goTo(page, url);
    if ((await rows().count()) > 0) break;
  }
  await rows().first().click();
  await page.waitForTimeout(1200);
};

// The edit dialog of the first router of the workspace, on one of its routing models. The workspace needs a
// router with candidates for that model and a decision model: `smart_router_refs`, `intent_router_refs` with
// their descriptions, `decision_model_ref`
const editRouter = (mode) => async (page) => {
  await page.locator('.table tr:has(code:has-text("-router")) button:text-is("Edit")').first().click();
  await page.waitForTimeout(900);
  await page.locator(`dialog.modal button:has-text("${mode}")`).first().click();
  await page.waitForTimeout(600);
};

// The edit dialog of the first router of the workspace serving named models (`endpoints`), which opens on them. The
// workspace needs such a router, its models with their routing model and candidates
const editNamedRouter = async (page) => {
  await page.locator('.table tr:has(code):not(:has(code:has-text("-router"))):not(:has(code:has-text("_default"))):has(button:text-is("Edit")) button:text-is("Edit")').first().click();
  await page.waitForTimeout(900);
};

// the editor of a content policy, narrowed to the calls of two api keys, closed without saving
const editGuardrail = async (page) => {
  await page.locator('.table button:text-is("Edit")').first().click();
  await page.waitForTimeout(900);
  const modal = page.locator('dialog.modal');
  await modal.locator('button:has-text("Add a filter")').click();
  await page.waitForTimeout(400);
  await modal.locator('.filter-row select').nth(1).selectOption('is_one_of');
  await modal.locator('.filter-row input.input').last().fill('apikey_partner_a, apikey_partner_b');
  await page.waitForTimeout(400);
};

// the edit form of a key limited to two models and expiring in 90 days, closed without saving
const editKey = async (page) => {
  const modal = page.locator('dialog.modal');
  await modal.locator('select').first().selectOption('90');
  await modal.locator('.segmented button:text-is("Selected models")').click();
  const models = modal.locator('.model-checklist-items input[type="checkbox"]');
  await models.first().waitFor({ timeout: 20000 });
  for (let i = 0; i < Math.min(2, await models.count()); i++) await models.nth(i).check();
  await page.waitForTimeout(500);
};

// `element` narrows the capture to one block of the page; `viewport` keeps an overlay (modal, drawer)
// in frame instead of capturing the whole scrolled page; `height` gives the shot a viewport of its own
// height, for an overlay taller than the default one
const SHOTS = [
  { name: 'workspaces', url: studio('/'), viewport: true },
  // the conditions only: nothing is accepted
  { name: 'free-start', url: studio('/'), viewport: true, element: 'dialog.modal', before: clickFirst('button:has-text("Try free models")') },
  { name: 'free-providers', url: ws('/free-providers'), viewport: true },
  { name: 'overview', url: ws('/overview') },
  { name: 'providers', url: ws('/providers') },
  // a workspace easily reaches a hundred models: the first screen says it all
  { name: 'models', url: ws('/models'), viewport: true },
  // how the models behave in the workspace, the busiest first (needs user analytics)
  { name: 'models-health', url: ws('/models'), viewport: true, before: sortModels('calls') },
  // what a model that does not chat is tried with: image, embedding, speech, transcription, moderation, OCR
  { name: 'models-playground', url: ws('/models'), viewport: true, before: openPlayground },
  // an image model that edits: the picture it drew, what to change in it, and the picture it gives back
  { name: 'models-image-edit', url: ws('/models'), height: 1400, element: '.drawer .playground', before: openImageEditPlayground },
  // a model only served on the Responses API, tried from its card
  { name: 'models-responses', url: ws('/models'), height: 1400, element: '.drawer .playground', before: openResponsesPlayground },
  // a decision model: typed questions about a state, answered with probabilities
  { name: 'models-decision', url: ws('/models'), height: 1400, element: '.drawer .playground', before: openDecisionPlayground },
  // the estimate stays on for the next visits of the page (local storage): keep this shot after the other models ones
  {
    name: 'models-estimate',
    url: ws('/models'),
    viewport: true,
    before: steps(clickFirst('button:has-text("Estimate costs")'), clickFirst('.estimate-panel button:text-is("RAG answer")')),
  },
  { name: 'chat', url: ws('/chat'), viewport: true, before: openConversation({ compare: false, title: process.env.CHAT_TITLE }) },
  { name: 'chat-compare', url: ws('/chat'), viewport: true, before: openConversation({ compare: true, title: process.env.COMPARE_TITLE }) },
  // what the endpoint of the workspace serves: every endpoint, the first one open on its snippet
  { name: 'api', url: ws('/api') },
  { name: 'api-keys', url: ws('/keys') },
  { name: 'api-key-edit', url: ws('/keys'), viewport: true, before: steps(clickFirst('td.actions button:text-is("Edit")'), editKey) },
  { name: 'guardrails', url: ws('/guardrails') },
  { name: 'guardrail-filters', url: ws('/guardrails'), viewport: true, before: editGuardrail },
  { name: 'routing', url: ws('/routing') },
  // the dialog alone, in a viewport tall enough for it to show its whole form without scrolling
  { name: 'router-smart', url: ws('/routing'), height: 1900, element: 'dialog.modal', before: editRouter('Smart router') },
  { name: 'router-intent', url: ws('/routing'), height: 1900, element: 'dialog.modal', before: editRouter('Intent router') },
  { name: 'router-named', url: ws('/routing'), height: 1900, element: 'dialog.modal', before: editNamedRouter },
  { name: 'tools', url: ws('/tools') },
  { name: 'presets', url: ws('/presets') },
  { name: 'mcp-server', url: ws('/mcp-server') },
  // a tool of the MCP server, called from the studio
  { name: 'mcp-playground', url: ws('/mcp-server'), element: '.card:has(h2:text-is("Playground"))', before: callMcpTool },
  { name: 'credits', url: ws('/credits') },
  { name: 'budget-edit', url: ws('/credits'), viewport: true, before: clickFirst('button:has-text("Edit")') },
  // a budget by consumer (the workspace needs one, with consumers in the current window): who consumed what of
  // their own limit and the extensions they took, then its form
  { name: 'budget-consumers', url: ws('/credits'), element: '.card:has(.badge:text-is("By consumer"))', before: clickFirst('.card:has(.badge:text-is("By consumer")) button:has-text("View consumers")') },
  { name: 'budget-by-consumer', url: ws('/credits'), height: 1400, element: 'dialog.modal', before: clickFirst('.card:has(.badge:text-is("By consumer")) button:has-text("Edit")') },
  { name: 'activity', url: ws('/activity?period=24h') },
  { name: 'activity-impact', url: ws('/activity?period=24h'), element: 'div.stack:has(> div > h2:has-text("Environmental impact"))' },
  { name: 'activity-trends', url: ws('/activity?tab=trends&period=24h'), before: clickAll(showTokens) },
  { name: 'activity-explore', url: ws('/activity?tab=explore&period=24h&metric=tokens&by=model&sub=apikey') },
  // a week: the mcp traffic of a demo gateway comes in bursts, a quiet day would show an empty tab
  { name: 'activity-mcp', url: ws('/activity?tab=mcp&period=7d') },
  { name: 'user-profile', url: ws(`/users/${encodeURIComponent(PROFILE_EMAIL)}`), before: clickFirst(showTokens) },
  { name: 'logs', url: ws('/logs?period=24h') },
  // a call of a session, so the details show more than dashes
  { name: 'log-details', url: ws(`/logs?period=24h&session=${SESSION}`), viewport: true, before: openLogCall },
  { name: 'settings', url: ws('/settings') },
];

async function settle(page) {
  await page.waitForLoadState('networkidle', { timeout: 20000 }).catch(() => {});
  await page
    .waitForFunction(() => !document.body.innerText.includes('Loading…'), null, { timeout: 60000 })
    .catch(() => console.warn('  still loading after 60s, capturing anyway'));
  // charts draw after their data, fonts after the first paint
  await page.waitForTimeout(1500);
}

(async () => {
  if (!process.env.OTO_USER || !process.env.OTO_PASSWORD) {
    console.error('OTO_USER and OTO_PASSWORD are required to open a backoffice session (on the same command line as node, or exported)');
    process.exit(1);
  }
  const { chromium } = loadPlaywright();
  const browser = await chromium.launch();
  const context = await browser.newContext({ viewport: { width: WIDTH, height: HEIGHT }, deviceScaleFactor: 1, colorScheme: 'dark' });
  // the same call as the login page: it sets the backoffice session cookie on the context
  const login = await context.request.post(`${BASE}/bo/simple/login`, {
    headers: { Accept: 'application/json' },
    data: { username: process.env.OTO_USER, password: process.env.OTO_PASSWORD },
  });
  if (!login.ok()) {
    console.error(`login failed: HTTP ${login.status()}`);
    process.exit(1);
  }
  const page = await context.newPage();
  const shots = ONLY.length ? SHOTS.filter((s) => ONLY.includes(s.name)) : SHOTS;
  for (const shot of shots) {
    const file = path.join(OUT, `ai-studio-${shot.name}.png`);
    process.stdout.write(`${shot.name.padEnd(18)} `);
    try {
      await page.setViewportSize({ width: WIDTH, height: shot.height || HEIGHT });
      await goTo(page, shot.url);
      if (shot.before) {
        await shot.before(page);
        await settle(page);
      }
      // clicking a control scrolls it into view, and a full page capture would then stitch the sticky
      // topbar where the page was left: every shot starts again from the top of the page
      await page.evaluate(() => window.scrollTo(0, 0));
      await page.waitForTimeout(400);
      if (shot.element) {
        await page.locator(shot.element).first().screenshot({ path: file });
      } else {
        await page.screenshot({ path: file, fullPage: !shot.viewport });
      }
      console.log(`-> ${path.relative(process.cwd(), file)}`);
    } catch (e) {
      console.log(`FAILED: ${e.message.split('\n')[0]}`);
    }
  }
  await browser.close();
})();
