// Values injected by the html page served by the extension (see studio/studio.scala). When running
// on the vite dev server they are fetched from the extension instead (see `loadBootstrap`).

const DEFAULT_CONFIG = {
  enabled: true,
  domain: 'oto.tools',
  exposure: 'subdomain',
  route_path: '/v1',
  public_scheme: 'http',
  public_port: '',
  default_throttling_quota: 10000000,
  default_daily_quota: 10000000,
  default_monthly_quota: 10000000,
  conversations_store: 'redis',
};

export const bootstrap = {
  basePath: '/extensions/cloud-apim/ai-studio',
  adminUrl: '/bo/dashboard',
  extensionId: 'cloud-apim.extensions.LlmExtension',
  user: { email: 'unknown', name: 'unknown', superAdmin: false, rights: [] },
  config: DEFAULT_CONFIG,
  otoroshi: { version: 'dev' },
};

function apply(values) {
  Object.assign(bootstrap, values, { config: { ...DEFAULT_CONFIG, ...((values && values.config) || {}) } });
}

// `global` and `url` name the bootstrap of the studio being loaded: AI Studio by default, MCP Studio from its own
// entry (src/mcp/main.jsx), which the extension serves at its own base path
export async function loadBootstrap({ global = '__AI_STUDIO__', url = '/extensions/cloud-apim/extensions/ai-extension/studio/bootstrap' } = {}) {
  if (window[global]) {
    apply(window[global]);
    return;
  }
  const res = await fetch(url, { credentials: 'include' });
  if (res.status === 401) {
    window.location.href = `${import.meta.env.DEV ? import.meta.env.VITE_OTOROSHI_URL || 'http://otoroshi.oto.tools:9999' : ''}/bo/dashboard`;
    throw new Error('not logged in');
  }
  apply(await res.json());
  if (import.meta.env.DEV) bootstrap.adminUrl = `${import.meta.env.VITE_OTOROSHI_URL || 'http://otoroshi.oto.tools:9999'}/bo/dashboard`;
}

export function currentTenant() {
  try {
    return window.localStorage.getItem('Otoroshi-Tenant') || 'default';
  } catch (e) {
    return 'default';
  }
}

// works in another tenant from now on, the backoffice too (it reads the same entry)
export function switchTenant(tenant) {
  try {
    window.localStorage.setItem('Otoroshi-Tenant', tenant);
  } catch (e) {
    // the studio keeps working in its tenant
  }
}
