// The free offers of the providers (GET /free-offers): how much each one asks, what its conditions are in words, and
// the offer a pasted key belongs to. Nothing here depends on the browser, see test/freeoffers.test.js.

// what connecting an offer takes, the easiest first
export const EFFORTS = [
  { id: 'none', label: 'No account', hint: 'Works right away, without a key' },
  { id: 'signin', label: 'One click', hint: 'Sign in at the provider, it gives the key to the studio' },
  { id: 'free', label: 'Free account, no card', hint: 'Create an account, copy its key here' },
  { id: 'unsure', label: 'Free account', hint: 'Whether a card is asked is not known' },
  { id: 'trial', label: 'Trial credit, card or phone number', hint: 'A credit that ends, or something asked to open the account' },
];

export function effortOf(offer) {
  if (offer.start) return 'none';
  if (offer.connect) return 'signin';
  if (offer.type === 'trial-credit' || offer.card_required === true || offer.phone_required === true) return 'trial';
  return offer.card_required === false ? 'free' : 'unsure';
}

// a text of the source ends as it wants
const sentence = (text) => `${text.trim().replace(/[.\s]+$/, '')}.`;

// The conditions of an offer, as sentences: ours first, then what the source of the offers says. What it does not say
// is said too when it matters, a silence is not a yes
export function conditionsOf(offer) {
  const list = [...(offer.conditions || [])];
  if (list.length === 0) {
    if (offer.trains_on_prompts === true) list.push('What you send can be used to train models. Do not send personal or confidential data.');
    else if (offer.trains_on_prompts === false) list.push('According to our source, what you send is not used to train models.');
    else list.push('Whether what you send is used to train models is not known: do not send personal or confidential data.');
    if (offer.retention) list.push(sentence(`What it keeps: ${offer.retention}`));
  }
  // an offer that starts without an account has none to open twice
  if (offer.one_account_only === true && !offer.start) list.push('One account per person: opening several is against its terms.');
  if (offer.commercial_use === false) list.push('Not for a commercial use.');
  else if (offer.commercial_use === 'conditional') list.push(sentence(`Commercial use under conditions${offer.commercial_condition ? `: ${offer.commercial_condition}` : ''}`));
  if (offer.card_required === true) list.push('A payment card is asked: what goes past the free offer may be billed to you.');
  if (offer.phone_required === true) list.push('A phone number is asked to open the account.');
  if (offer.expires) list.push(sentence(`The offer ends after ${offer.expires}`));
  return list;
}

const listOf = (value) => (Array.isArray(value) ? value : value ? [value] : []);

const unquote = (value) => {
  const v = value.trim();
  const quoted = v.match(/^(['"])(.*?)\1/);
  return quoted ? quoted[2] : v.replace(/\s+#.*$/, '').replace(/,$/, '');
};

/**
 * What a pasted text gives: the accounts recognized, by the name of the variable (`GROQ_API_KEY=…`, a `.env` file) or by
 * how the key starts, and the ones that are not. A key is never tried at a provider to find out whose it is: an unknown
 * one is left to the person who pasted it. A key that is recognized as nothing free (a paid OpenAI key in the same
 * file) is ignored, only its name is shown.
 */
export function readKeys(text, offers) {
  const byEnv = new Map();
  const fieldEnv = new Map();
  const prefixes = [];
  offers.forEach((offer) => {
    listOf(offer.env).forEach((name) => byEnv.set(name.toUpperCase(), offer));
    (offer.fields || []).forEach((field) => listOf(field.env).forEach((name) => fieldEnv.set(name.toUpperCase(), { offer, field })));
    (offer.prefixes || []).forEach((prefix) => prefixes.push({ prefix, offer }));
  });
  prefixes.sort((a, b) => b.prefix.length - a.prefix.length);
  const ofPrefix = (token) => (prefixes.find((p) => token.startsWith(p.prefix)) || {}).offer;

  const accounts = new Map();
  const fields = new Map();
  const unknown = [];
  const add = (offer, token) => {
    // one account per offer: the first one is kept
    if (!accounts.has(offer.id)) accounts.set(offer.id, { offer, token, fields: {} });
  };
  (text || '').split(/\r?\n/).forEach((raw) => {
    const line = raw.trim();
    if (!line || line.startsWith('#')) return;
    const named = line.match(/^(?:export\s+|set\s+)?["']?([A-Za-z_][A-Za-z0-9_]*)["']?\s*[=:]\s*(.*)$/);
    if (named) {
      const name = named[1].toUpperCase();
      const value = unquote(named[2]);
      if (!value) return;
      if (fieldEnv.has(name)) {
        const { offer, field } = fieldEnv.get(name);
        fields.set(offer.id, { ...(fields.get(offer.id) || {}), [field.name]: value });
        return;
      }
      const offer = byEnv.get(name) || ofPrefix(value);
      if (offer) add(offer, value);
      else unknown.push({ name: named[1] });
      return;
    }
    unquote(line)
      .split(/[\s,;]+/)
      .filter((token) => token.length > 0)
      .forEach((token) => {
        const offer = ofPrefix(token);
        if (offer) add(offer, token);
        else if (token.length >= 16) unknown.push({ token });
      });
  });
  return {
    accounts: [...accounts.values()].map((a) => ({ ...a, fields: fields.get(a.offer.id) || {} })),
    unknown,
  };
}

// until when the limit of a provider is reached, for all its models or for some: null when it is not, or not any more
export function limitOf(exhausted, now = Date.now()) {
  const list = (exhausted || []).filter((e) => e.until > now);
  if (list.length === 0) return null;
  const account = list.find((e) => !e.model);
  return account ? { until: account.until, guess: account.until_from === 'guess', models: [] } : { until: Math.min(...list.map((e) => e.until)), guess: list.every((e) => e.until_from === 'guess'), models: list.map((e) => e.model) };
}

// the fields an account still needs before it can be connected
export const missingFields = (account) =>
  (account.offer.fields || []).filter((f) => {
    const value = (account.fields[f.name] || '').trim();
    return !value || (f.pattern && !new RegExp(f.pattern).test(value));
  });

// where OpenRouter sends the user back: only a https page or one of this computer, a code to paste otherwise
export function callbackFor(location, basePath, wsId, offerId) {
  const local = ['localhost', '127.0.0.1'].includes(location.hostname);
  if (location.protocol !== 'https:' && !local) return null;
  return `${location.origin}${basePath}/workspaces/${encodeURIComponent(wsId)}/free-providers?signin=${encodeURIComponent(offerId)}`;
}
