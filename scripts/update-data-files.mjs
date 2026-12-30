#!/usr/bin/env node
// Refreshes the data files bundled in src/main/resources/data from their upstream sources:
//
// - ltllm-prices.json   the LiteLLM price table (costs tracking)
// - openrouter-models.json  the models OpenRouter serves with their prices, which LiteLLM no longer lists (costs tracking)
// - catalog.json        the models.dev catalog (models metadata, costs tracking fallback)
// - eg-models.json      the EcoLogits models (environmental impacts)
// - eg-elec.json        the EcoLogits electricity mixes (environmental impacts)
// - coding-index.json   the Epoch Capabilities Index of Epoch AI (code router)
// - free-offers.json    the free offers of the providers and their conditions, of Free LLM API Hub (AI Studio)
//
// Every file is downloaded, parsed and checked before it replaces the bundled one, and a file that lost more
// than 20% of its entries is refused: an upstream breakage should not silently empty a price table.
//
// usage: node scripts/update-data-files.mjs [--only litellm,openrouter,models.dev,ecologits,epoch,free-offers] [--check] [--force] [--out <dir>]
//
//   --only   the sources to refresh (default: all of them)
//   --check  downloads and checks everything, writes nothing
//   --force  writes a file even when it lost more than 20% of its entries
//   --out    writes the files in another directory than src/main/resources/data
//
// The data of Epoch AI is under CC BY 4.0 (https://epoch.ai/benchmarks/use-this-data): it can be redistributed with
// credit, given in the bundled file, in NOTICE and in the documentation of the router. Only the index is read: the other
// files of their archive have results taken from others (`*_external.csv`), which keep the license of their source.
//
// The data of Free LLM API Hub is under the MIT license, credited in the bundled file, in NOTICE and where AI Studio shows
// it. Only what the studio shows is kept, without the fields taken from others (`model_tier*`, CC BY 4.0). What it takes to
// connect each offer is ours, in custom-free-offers.json, which this script never writes.
//
// Requires node 18 or later (global fetch), no dependency.

import { existsSync, readFileSync, renameSync, writeFileSync, mkdirSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const DEFAULT_OUT = join(ROOT, 'src', 'main', 'resources', 'data');
const TIMEOUT_MS = 120_000;
const RETRIES = 2;
const MAX_SHRINK = 0.2;

const isObject = (v) => v !== null && typeof v === 'object' && !Array.isArray(v);

function invalid(message) {
  throw new Error(`unexpected content: ${message}`);
}

const MODELS_DEV_URL = 'https://models.dev/catalog.json';
const OPENROUTER_URL = 'https://openrouter.ai/api/v1/models';
// the scores of the index, also in https://epoch.ai/data/benchmark_data.zip
const EPOCH_URL = 'https://epoch.ai/data/eci_scores.csv';
const EPOCH_CREDIT = "Epoch AI, 'Capabilities & benchmarking'. Published online at epoch.ai. Retrieved from https://epoch.ai/benchmarks. CC BY 4.0.";
// The models Epoch sets the scale of its index with, and may set again. The router reads the index on a fixed scale
// (`CodingIndex.scoreOf`): with other values here, that scale has to be worked out again before the file is refreshed
const EPOCH_SCALE = { 'Claude 3.5 Sonnet': 130, 'GPT-5': 150 };

// the rows of a csv file, as objects keyed by its header: a quoted field may hold commas, line breaks and doubled quotes
function parseCsv(text) {
  const rows = [];
  let row = [];
  const field = /(?:"((?:[^"]|"")*)"|([^",\r\n]*))(,|\r?\n|$)/y;
  while (field.lastIndex < text.length) {
    const at = field.lastIndex;
    const match = field.exec(text);
    if (!match) invalid(`not a csv, at character ${at}`);
    row.push(match[1] !== undefined ? match[1].replaceAll('""', '"') : match[2]);
    if (match[3] !== ',') {
      rows.push(row);
      row = [];
    }
  }
  // a last line ending with an empty field and no line break
  if (row.length) rows.push(row);
  const [header = [], ...lines] = rows;
  return lines.filter((l) => l.length > 1).map((l) => Object.fromEntries(header.map((name, i) => [name, l[i] ?? ''])));
}

// the scores of the index, as the bundled file keeps them: `{ models: [{ name, organization, date, eci }] }`
function epochScores(text) {
  const models = parseCsv(text).map((row) => {
    if (!row.Model || !/^\d{4}-\d{2}-\d{2}$/.test(row.date) || !row.eci || !Number.isFinite(Number(row.eci))) {
      invalid(`a model has no name, date or index: ${JSON.stringify(row)}`);
    }
    return { name: row.Model, organization: row.Organization, date: row.date, eci: Number(row.eci) };
  });
  for (const [name, eci] of Object.entries(EPOCH_SCALE)) {
    const found = models.find((m) => m.name === name);
    if (!found || found.eci !== eci) invalid(`the scale of the index changed, ${name} is at ${found ? found.eci : 'nothing'} instead of ${eci}`);
  }
  return { models };
}

// The models OpenRouter prices, as the bundled file keeps them: its public api answers with `data`, a list of
// models with a long description each, the bundled file keeps `data` with what costs tracking reads of a model
function openRouterPriced(json) {
  if (!isObject(json) || !Array.isArray(json.data)) invalid('no `data` array');
  if (json.data.some((m) => !isObject(m) || typeof m.id !== 'string')) invalid('a model has no id');
  return json.data
    .filter((m) => isObject(m.pricing))
    .map((m) => ({
      id: m.id,
      name: m.name,
      context_length: m.context_length,
      architecture: isObject(m.architecture) ? { input_modalities: m.architecture.input_modalities, output_modalities: m.architecture.output_modalities } : undefined,
      pricing: m.pricing,
      top_provider: isObject(m.top_provider) ? { context_length: m.top_provider.context_length, max_completion_tokens: m.top_provider.max_completion_tokens } : undefined,
    }));
}

const FREE_OFFERS_URL = 'https://raw.githubusercontent.com/pacocartones/free-llm-api-hub/main/data/providers.json';
const FREE_OFFERS_CREDIT = 'Data from Free LLM API Hub (freellmapihub.com), MIT License, Copyright (c) 2026 Tweakeo, Inc.';

// The offers AI Studio can connect, as the bundled file keeps them: text models behind an OpenAI compatible api. What is
// not known stays null, which is not the same as no
function freeOffers(json) {
  if (!isObject(json) || !Array.isArray(json.providers)) invalid('no `providers` array');
  const known = (v) => (v === undefined ? null : v);
  return json.providers
    .filter((p) => p.is_text_llm && p.openai_compatible && p.openai_base_url)
    .map((p) => {
      if (typeof p.slug !== 'string' || typeof p.name !== 'string' || typeof p.free_type !== 'string') invalid(`an offer has no slug, name or type: ${JSON.stringify(p).slice(0, 200)}`);
      if (!/^https:\/\//.test(p.openai_base_url)) invalid(`the api of ${p.slug} is not on https`);
      const policy = isObject(p.data_policy) ? p.data_policy : {};
      return {
        id: p.slug,
        name: p.name,
        type: p.free_type,
        offer: p.free_tier,
        limits: p.rate_limits,
        notes: known(p.notes),
        models: Array.isArray(p.models_free) ? p.models_free : [],
        base_url: p.openai_base_url,
        env_key: known(p.env_key),
        keys_url: known(p.keys_url),
        docs_url: known(p.docs_url),
        card_required: known(p.card_required),
        phone_required: known(p.phone_required),
        commercial_use: known(p.commercial_ok),
        commercial_condition: known(p.commercial_ok_condition),
        one_account_only: known(p.multi_account_forbidden),
        trains_on_prompts: known(policy.trains_on_prompts),
        retention: known(policy.retention),
        expires: known(p.expires),
        checked: known(p.last_verified),
      };
    });
}

const SOURCES = [
  {
    source: 'litellm',
    file: 'ltllm-prices.json',
    url: 'https://raw.githubusercontent.com/BerriAI/litellm/refs/heads/main/model_prices_and_context_window.json',
    // models, the documentation entry aside
    count: (json) => {
      if (!isObject(json) || !isObject(json.sample_spec)) invalid('no `sample_spec` entry');
      const entries = Object.entries(json).filter(([name]) => name !== 'sample_spec');
      if (entries.some(([, v]) => !isObject(v))) invalid('an entry is not an object');
      return entries.length;
    },
  },
  {
    source: 'openrouter',
    file: 'openrouter-models.json',
    url: OPENROUTER_URL,
    count: (json) => openRouterPriced(json).length,
    // one model a line, sorted by id: a price change is a one line diff
    format: (json) => {
      const models = openRouterPriced(json).sort((a, b) => a.id.localeCompare(b.id));
      return `{\n  "origin": ${JSON.stringify(OPENROUTER_URL)},\n  "data": [\n${models.map((m) => `    ${JSON.stringify(m)}`).join(',\n')}\n  ]\n}\n`;
    },
  },
  {
    source: 'models.dev',
    file: 'catalog.json',
    url: MODELS_DEV_URL,
    // models served by the providers, the section the gateway reads first
    count: (json) => {
      if (!isObject(json) || !isObject(json.providers)) invalid('no `providers` object');
      if (json.models !== undefined && !isObject(json.models)) invalid('`models` is not an object');
      return Object.values(json.providers).reduce((acc, p) => {
        if (!isObject(p) || !isObject(p.models)) invalid('a provider has no `models` object');
        return acc + Object.keys(p.models).length;
      }, 0);
    },
    // served minified: kept readable, and tagged with where it comes from
    format: (json) => JSON.stringify({ origin: MODELS_DEV_URL, ...json }, null, 4) + '\n',
  },
  {
    source: 'ecologits',
    file: 'eg-models.json',
    url: 'https://raw.githubusercontent.com/mlco2/ecologits/refs/heads/main/ecologits/data/models.json',
    count: (json) => {
      if (!isObject(json) || !Array.isArray(json.models)) invalid('no `models` array');
      if (json.aliases !== undefined && !Array.isArray(json.aliases)) invalid('`aliases` is not an array');
      return json.models.length;
    },
  },
  {
    source: 'ecologits',
    file: 'eg-elec.json',
    url: 'https://raw.githubusercontent.com/mlco2/ecologits/refs/heads/main/ecologits/data/electricity_mixes.json',
    count: (json) => {
      if (!isObject(json) || !Array.isArray(json.electricity_mixes)) invalid('no `electricity_mixes` array');
      if (json.electricity_mixes.some((m) => !isObject(m) || typeof m.name !== 'string')) invalid('an electricity mix has no name');
      return json.electricity_mixes.length;
    },
  },
  {
    source: 'epoch',
    file: 'coding-index.json',
    url: EPOCH_URL,
    parse: epochScores,
    count: (json) => {
      if (!isObject(json) || !Array.isArray(json.models)) invalid('no `models` array');
      return json.models.length;
    },
    // one model a line, the best ones first: a score change is a one line diff
    format: (json) => {
      const models = json.models.sort((a, b) => b.eci - a.eci || a.name.localeCompare(b.name));
      return `{\n  "origin": ${JSON.stringify(EPOCH_URL)},\n  "credit": ${JSON.stringify(EPOCH_CREDIT)},\n  "models": [\n${models.map((m) => `    ${JSON.stringify(m)}`).join(',\n')}\n  ]\n}\n`;
    },
  },
  {
    source: 'free-offers',
    file: 'free-offers.json',
    url: FREE_OFFERS_URL,
    // the bundled file is read again to compare the counts: its offers are already reduced
    count: (json) => (Array.isArray(json.offers) ? json.offers.length : freeOffers(json).length),
    // one offer a line, by id: a condition that changes is a one line diff
    format: (json) => {
      const offers = freeOffers(json).sort((a, b) => a.id.localeCompare(b.id));
      const head = { origin: FREE_OFFERS_URL, credit: FREE_OFFERS_CREDIT, version: json.version, generated: json.generated };
      return `${JSON.stringify(head, null, 2).slice(0, -2)},\n  "offers": [\n${offers.map((o) => `    ${JSON.stringify(o)}`).join(',\n')}\n  ]\n}\n`;
    },
  },
];

function parseArgs(argv) {
  const args = { only: null, check: false, force: false, out: DEFAULT_OUT };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--check') args.check = true;
    else if (arg === '--force') args.force = true;
    else if (arg === '--only') args.only = (argv[++i] || '').split(',').map((s) => s.trim()).filter(Boolean);
    else if (arg === '--out') args.out = resolve(argv[++i] || '');
    else if (arg === '-h' || arg === '--help') {
      console.log('usage: node scripts/update-data-files.mjs [--only litellm,openrouter,models.dev,ecologits,epoch,free-offers] [--check] [--force] [--out <dir>]');
      process.exit(0);
    } else {
      console.error(`unknown argument: ${arg}`);
      process.exit(2);
    }
  }
  const known = [...new Set(SOURCES.map((s) => s.source))];
  const unknown = (args.only || []).filter((s) => !known.includes(s));
  if (unknown.length) {
    console.error(`unknown source(s): ${unknown.join(', ')}, expected ${known.join(', ')}`);
    process.exit(2);
  }
  return args;
}

async function download(url) {
  let lastError;
  for (let attempt = 0; attempt <= RETRIES; attempt++) {
    try {
      const res = await fetch(url, { signal: AbortSignal.timeout(TIMEOUT_MS), headers: { 'User-Agent': 'otoroshi-llm-extension-data-update' } });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      return await res.text();
    } catch (e) {
      lastError = e;
      if (attempt < RETRIES) await new Promise((r) => setTimeout(r, 1000 * (attempt + 1)));
    }
  }
  throw new Error(`download failed: ${lastError.message}`);
}

function currentCount(entry, path) {
  if (!existsSync(path)) return null;
  try {
    return entry.count(JSON.parse(readFileSync(path, 'utf8')));
  } catch (e) {
    return null;
  }
}

const kb = (bytes) => `${Math.round(bytes / 1024)} kB`;

async function refresh(entry, args) {
  const target = join(args.out, entry.file);
  const text = await download(entry.url);
  let json;
  if (entry.parse) {
    json = entry.parse(text);
  } else {
    try {
      json = JSON.parse(text);
    } catch (e) {
      throw new Error(`not json: ${e.message}`);
    }
  }
  const count = entry.count(json);
  if (count === 0) invalid('no entry at all');
  const before = currentCount(entry, target);
  if (before !== null && count < before * (1 - MAX_SHRINK) && !args.force) {
    throw new Error(`${count} entries instead of ${before}, refused (use --force to write it anyway)`);
  }
  const content = entry.format ? entry.format(json) : text;
  const previous = existsSync(target) ? readFileSync(target, 'utf8') : null;
  const changed = previous !== content;
  if (changed && !args.check) {
    mkdirSync(args.out, { recursive: true });
    const tmp = `${target}.tmp`;
    writeFileSync(tmp, content);
    renameSync(tmp, target);
  }
  const counts = before === null ? `${count} entries` : `${before} -> ${count} entries`;
  const status = !changed ? 'unchanged' : args.check ? 'would be updated' : 'updated';
  return { changed, message: `${counts}, ${kb(Buffer.byteLength(content))}, ${status}` };
}

async function main() {
  if (typeof fetch !== 'function') {
    console.error('node 18 or later is required');
    process.exit(2);
  }
  const args = parseArgs(process.argv.slice(2));
  const entries = SOURCES.filter((s) => !args.only || args.only.includes(s.source));
  console.log(`${args.check ? 'checking' : 'refreshing'} ${entries.length} file(s) in ${args.out}`);
  const results = await Promise.allSettled(entries.map((e) => refresh(e, args)));
  let failures = 0;
  let written = 0;
  results.forEach((r, i) => {
    const entry = entries[i];
    if (r.status === 'fulfilled') {
      if (r.value.changed) written++;
      console.log(`  ok    ${entry.file.padEnd(22)} ${r.value.message}`);
    } else {
      failures++;
      console.log(`  error ${entry.file.padEnd(22)} ${r.reason.message} (${entry.url})`);
    }
  });
  if (!args.check && written > 0) {
    console.log('\nprices, catalogs or scores changed: run the costs, metadata and coding index suites before committing:');
    console.log('  sbt "testOnly *CodingIndexSuite *ModelsMetadataSuite *CostsTestSuite *RequiredCostsSuite *OpenRouterCostsSuite *NonTextCostsSuite *StudioApiSuite *ChatHandOverSuite *GuardrailsAccountingSuite *ModerationUsageSuite *DecisionModelsSuite *DecisionModelsResilienceSuite"');
  }
  process.exit(failures ? 1 : 0);
}

main();
