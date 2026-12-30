// The free offers in the studio (src/lib/freeoffers.js), run with `npm test` (node --test).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { callbackFor, conditionsOf, effortOf, limitOf, missingFields, readKeys } from '../src/lib/freeoffers.js';

const GROQ = { id: 'groq', env: ['GROQ_API_KEY'], prefixes: ['gsk_'], fields: [] };
const CLOUDFLARE = {
  id: 'cloudflare',
  env: ['CLOUDFLARE_API_TOKEN', 'CLOUDFLARE_API_KEY'],
  prefixes: [],
  fields: [{ name: 'account_id', env: ['CLOUDFLARE_ACCOUNT_ID'], pattern: '^[a-f0-9]{32}$' }],
};
const LONG = { id: 'openrouter', env: ['OPENROUTER_API_KEY'], prefixes: ['sk-or-'], fields: [] };
const OFFERS = [GROQ, CLOUDFLARE, LONG];
const ids = (read) => read.accounts.map((a) => a.offer.id);

test('a pasted key is recognized by how it starts', () => {
  const read = readKeys('  gsk_abcdefghijklmnop  ', OFFERS);
  assert.deepEqual(ids(read), ['groq']);
  assert.equal(read.accounts[0].token, 'gsk_abcdefghijklmnop');
  assert.deepEqual(ids(readKeys('gsk_aaa, sk-or-v1-bbb', OFFERS)), ['groq', 'openrouter']);
});

test('a .env file gives every account it has, with the fields of their urls', () => {
  const account = 'a'.repeat(32);
  const read = readKeys(
    ['# free', 'export GROQ_API_KEY="gsk_1"', `CLOUDFLARE_ACCOUNT_ID=${account}`, "CLOUDFLARE_API_TOKEN='cf-token'", 'OPENAI_API_KEY=sk-paid-0123456789', 'EMPTY=', 'NODE_ENV=production # x'].join('\r\n'),
    OFFERS
  );
  assert.deepEqual(ids(read), ['groq', 'cloudflare']);
  assert.equal(read.accounts[1].token, 'cf-token');
  assert.deepEqual(read.accounts[1].fields, { account_id: account });
  assert.deepEqual(missingFields(read.accounts[1]), []);
  // what is not free is named, its value goes nowhere
  assert.deepEqual(read.unknown, [{ name: 'OPENAI_API_KEY' }, { name: 'NODE_ENV' }]);
});

test('an account has one key, and says what it misses', () => {
  const read = readKeys('GROQ_API_KEY=gsk_first\nGROQ_API_KEY_2=gsk_second\nCLOUDFLARE_API_KEY=x', OFFERS);
  assert.equal(read.accounts.find((a) => a.offer.id === 'groq').token, 'gsk_first');
  assert.deepEqual(missingFields(read.accounts.find((a) => a.offer.id === 'cloudflare')).map((f) => f.name), ['account_id']);
});

test('an unknown key is left to who pasted it', () => {
  const read = readKeys('0123456789abcdef0123', OFFERS);
  assert.deepEqual(read, { accounts: [], unknown: [{ token: '0123456789abcdef0123' }] });
  assert.deepEqual(readKeys('hello', OFFERS), { accounts: [], unknown: [] });
});

test('the offers are told apart by what they ask', () => {
  assert.equal(effortOf({ start: true, type: 'perpetual' }), 'none');
  assert.equal(effortOf({ connect: 'openrouter', card_required: false }), 'signin');
  assert.equal(effortOf({ type: 'renewing-quota', card_required: false }), 'free');
  assert.equal(effortOf({ type: 'renewing-quota', card_required: null }), 'unsure');
  assert.equal(effortOf({ type: 'renewing-quota', card_required: false, phone_required: true }), 'trial');
  assert.equal(effortOf({ type: 'trial-credit', card_required: false }), 'trial');
});

test('the conditions say what is known, and what is not', () => {
  assert.match(conditionsOf({ trains_on_prompts: true })[0], /can be used to train/);
  assert.match(conditionsOf({ trains_on_prompts: null })[0], /is not known/);
  assert.deepEqual(conditionsOf({ conditions: ['ours'], trains_on_prompts: true }), ['ours']);
  assert.deepEqual(conditionsOf({ conditions: ['ours'], one_account_only: true, start: true }), ['ours']);
  assert.ok(conditionsOf({ one_account_only: true, commercial_use: false, card_required: true, phone_required: true, expires: '30 days' }).length === 6);
  assert.ok(conditionsOf({ commercial_use: 'conditional', commercial_condition: 'ask first.' }).includes('Commercial use under conditions: ask first.'));
});

test('the conditions of every bundled offer are words', () => {
  const data = JSON.parse(readFileSync(new URL('../../../src/main/resources/data/free-offers.json', import.meta.url), 'utf8'));
  data.offers.forEach((offer) => conditionsOf(offer).forEach((line) => assert.ok(!/undefined|null|\.\.$/.test(line), `${offer.id}: ${line}`)));
});

test('a limit is the one of the account, or of some of its models, until it is over', () => {
  assert.equal(limitOf(undefined), null);
  assert.equal(limitOf([{ model: null, until: 10 }], 20), null);
  assert.deepEqual(limitOf([{ model: 'a', until: 50, until_from: 'guess' }, { model: null, until: 90, until_from: 'offer' }], 20), { until: 90, guess: false, models: [] });
  assert.deepEqual(limitOf([{ model: 'a', until: 50, until_from: 'guess' }, { model: 'b', until: 40, until_from: 'guess' }], 20), { until: 40, guess: true, models: ['a', 'b'] });
});

test('a sign in comes back to a page of ours, over https or on this computer', () => {
  const at = (url) => callbackFor(new URL(url), '/studio', 'w1', 'openrouter');
  assert.equal(at('https://gw.acme.com/studio/x'), 'https://gw.acme.com/studio/workspaces/w1/free-providers?signin=openrouter');
  assert.equal(at('http://localhost:5173/x'), 'http://localhost:5173/studio/workspaces/w1/free-providers?signin=openrouter');
  assert.equal(at('http://studio.oto.tools:9999/x'), null);
});
