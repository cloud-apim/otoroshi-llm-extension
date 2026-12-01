import { useEffect, useMemo, useRef, useState } from 'react';
import { useStudio } from '../App';
import { Icon } from '../../components/icons';

// the version of the MCP Apps protocol the studio speaks
export const MCP_APPS_PROTOCOL = '2026-01-26';

const SOURCE = /^(https?|wss?):\/\/(\*\.)?[A-Za-z0-9.-]+(:[0-9]{1,5})?$/;
const sources = (list) => (Array.isArray(list) ? list.filter((d) => typeof d === 'string' && SOURCE.test(d)) : []);
const directive = (name, list, base = []) => {
  const all = [...base, ...list];
  return `${name} ${all.length > 0 ? all.join(' ') : "'none'"}`;
};

/**
 * The content security policy an MCP App runs under, from the `_meta.ui.csp` of its resource: its own inline
 * scripts and styles, the hosts it declares, nothing else. The hosts of MCP Apps enforce it the same way.
 */
export function cspOf(meta) {
  const csp = (meta && meta.ui && meta.ui.csp) || {};
  const resources = sources(csp.resourceDomains);
  return [
    "default-src 'none'",
    directive('script-src', resources, ["'unsafe-inline'"]),
    directive('style-src', resources, ["'unsafe-inline'"]),
    directive('img-src', resources, ['data:', 'blob:']),
    directive('font-src', resources, ['data:']),
    directive('media-src', resources, ['data:', 'blob:']),
    directive('connect-src', sources(csp.connectDomains)),
    directive('frame-src', sources(csp.frameDomains)),
    directive('base-uri', sources(csp.baseUriDomains)),
    "form-action 'none'",
  ].join('; ');
}

// The frame of an app has an origin of its own, opaque (the app never gets the one of the studio, nor its session):
// there, the storage and the cookies of the page throw, and the scripts of many apps stop on it. Hosts serve apps
// from a sandbox domain where they work; here they are kept in memory, for as long as the frame lives.
const STORAGE_SHIM = `<script>(function () {
  function mem() { var d = {}; return { getItem: function (k) { return Object.prototype.hasOwnProperty.call(d, k) ? d[k] : null; }, setItem: function (k, v) { d[k] = String(v); }, removeItem: function (k) { delete d[k]; }, clear: function () { d = {}; }, key: function (i) { return Object.keys(d)[i] || null; }, get length() { return Object.keys(d).length; } }; }
  ['localStorage', 'sessionStorage'].forEach(function (n) { try { window[n].length; } catch (e) { try { Object.defineProperty(window, n, { value: mem(), configurable: true }); } catch (e2) {} } });
  try { document.cookie; } catch (e) { var jar = {}; try { Object.defineProperty(document, 'cookie', { configurable: true, get: function () { return Object.keys(jar).map(function (k) { return k + '=' + jar[k]; }).join('; '); }, set: function (v) { var p = String(v).split(';')[0], i = p.indexOf('='); if (i > 0) jar[p.substring(0, i).trim()] = p.substring(i + 1).trim(); } }); } catch (e2) {} }
})();</script>`;

// the html of the app with its policy first in its head, then what its scripts expect of a page
function withPolicy(html, meta) {
  const tag = `<meta http-equiv="Content-Security-Policy" content="${cspOf(meta).replace(/"/g, '&quot;')}">${STORAGE_SHIM}`;
  if (/<head[^>]*>/i.test(html)) return html.replace(/<head[^>]*>/i, (m) => `${m}${tag}`);
  if (/<html[^>]*>/i.test(html)) return html.replace(/<html[^>]*>/i, (m) => `${m}<head>${tag}</head>`);
  return `<head>${tag}</head>${html}`;
}

const isRequest = (msg) => msg && msg.method && msg.id !== undefined && msg.id !== null;

/**
 * The host of an MCP App, the way Claude, ChatGPT or VS Code host one: the app runs in a sandboxed frame (scripts
 * only, an origin of its own, under the policy it declares), talks JSON-RPC with the studio through postMessage, gets
 * the input and the result of the tool call it shows, and calls tools and reads resources of the server through the
 * studio (`callTool`, `readResource`). What it says to the conversation goes to `onMessage` / `onModelContext`.
 * `onEvent` gets every message, both ways, for the debug views.
 */
export function AppHost({ html, meta, tool, toolInput, toolResult, callTool, readResource, onMessage, onModelContext, onEvent, maxHeight = 640, title }) {
  const studio = useStudio();
  const theme = (studio && studio.theme) || 'light';
  const frame = useRef(null);
  const ready = useRef(false);
  const latest = useRef({});
  const [height, setHeight] = useState(160);
  const [fullscreen, setFullscreen] = useState(false);
  const srcDoc = useMemo(() => withPolicy(html || '', meta), [html, meta]);
  const border = !(meta && meta.ui && meta.ui.prefersBorder === false);

  latest.current = { tool, toolInput, toolResult, callTool, readResource, onMessage, onModelContext, onEvent, theme, fullscreen, maxHeight };

  const context = () => ({
    theme: latest.current.theme,
    displayMode: latest.current.fullscreen ? 'fullscreen' : 'inline',
    availableDisplayModes: ['inline', 'fullscreen'],
    containerDimensions: { maxHeight: latest.current.maxHeight },
    locale: navigator.language,
    timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone,
    platform: 'web',
    userAgent: 'mcp-studio',
    ...(latest.current.tool ? { toolInfo: { tool: latest.current.tool } } : {}),
  });

  const send = (message) => {
    const target = frame.current && frame.current.contentWindow;
    if (!target) return;
    const full = { jsonrpc: '2.0', ...message };
    target.postMessage(full, '*');
    if (latest.current.onEvent) latest.current.onEvent({ dir: 'host', at: Date.now(), message: full });
  };
  const notify = (method, params) => send({ method, params });

  // a new frame for a new document: everything starts again
  useEffect(() => {
    ready.current = false;
    setHeight(160);
  }, [srcDoc]);

  useEffect(() => {
    const reply = (id, result) => send({ id, result });
    const fail = (id, code, message) => send({ id, error: { code, message } });
    const run = (id, promise) =>
      Promise.resolve(promise)
        .then((result) => reply(id, result || {}))
        .catch((e) => fail(id, -32603, (e && e.message) || 'failed'));

    const onMessageEvent = (event) => {
      if (!frame.current || event.source !== frame.current.contentWindow) return;
      const msg = event.data;
      if (!msg || msg.jsonrpc !== '2.0') return;
      const h = latest.current;
      if (h.onEvent) h.onEvent({ dir: 'app', at: Date.now(), message: msg });
      const params = msg.params || {};
      switch (msg.method) {
        case 'ui/initialize':
          reply(msg.id, {
            protocolVersion: MCP_APPS_PROTOCOL,
            hostInfo: { name: 'MCP Studio', version: '1.0.0' },
            hostCapabilities: {
              openLinks: {},
              serverTools: h.callTool ? {} : undefined,
              serverResources: h.readResource ? {} : undefined,
              logging: {},
              message: h.onMessage ? {} : undefined,
              updateModelContext: h.onModelContext ? {} : undefined,
            },
            hostContext: context(),
          });
          return;
        case 'ui/notifications/initialized':
          ready.current = true;
          notify('ui/notifications/tool-input', { arguments: h.toolInput || {} });
          if (h.toolResult) notify('ui/notifications/tool-result', h.toolResult);
          return;
        case 'ui/notifications/size-changed':
          if (typeof params.height === 'number') setHeight(Math.max(40, Math.ceil(params.height)));
          return;
        case 'tools/call':
          if (!h.callTool) return fail(msg.id, -32601, 'this host can not call tools here');
          return run(msg.id, h.callTool(params.name, params.arguments || {}));
        case 'resources/read':
          if (!h.readResource) return fail(msg.id, -32601, 'this host can not read resources here');
          return run(msg.id, h.readResource(params.uri));
        case 'ui/open-link':
          if (typeof params.url === 'string' && /^https?:\/\//.test(params.url)) {
            window.open(params.url, '_blank', 'noopener,noreferrer');
            return reply(msg.id, {});
          }
          return fail(msg.id, -32602, 'only http(s) links are opened');
        case 'ui/message':
          if (!h.onMessage) return fail(msg.id, -32601, 'there is no conversation here');
          return run(msg.id, h.onMessage(params));
        case 'ui/update-model-context':
          if (h.onModelContext) h.onModelContext(params);
          return reply(msg.id, {});
        case 'ui/request-display-mode': {
          const mode = params.mode === 'fullscreen' ? 'fullscreen' : 'inline';
          setFullscreen(mode === 'fullscreen');
          return reply(msg.id, { mode });
        }
        case 'notifications/message':
          return;
        case 'ping':
          return reply(msg.id, {});
        default:
          if (isRequest(msg)) fail(msg.id, -32601, `Method not found: ${msg.method}`);
      }
    };
    window.addEventListener('message', onMessageEvent);
    return () => window.removeEventListener('message', onMessageEvent);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // what changes once the app runs: its result (by what it holds: a caller may give an equal object at each render),
  // the theme, the display mode
  const resultKey = useMemo(() => JSON.stringify(toolResult || null), [toolResult]);
  useEffect(() => {
    if (ready.current && toolResult) notify('ui/notifications/tool-result', toolResult);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [resultKey]);
  useEffect(() => {
    if (ready.current) notify('ui/notifications/host-context-changed', { theme, displayMode: fullscreen ? 'fullscreen' : 'inline' });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [theme, fullscreen]);

  // the app is told it goes away
  useEffect(
    () => () => {
      if (ready.current) notify('ui/resource-teardown', {});
    },
    // eslint-disable-next-line react-hooks/exhaustive-deps
    []
  );

  return (
    <div className={`app-host ${fullscreen ? 'fullscreen' : ''} ${border ? 'bordered' : ''}`}>
      {fullscreen && (
        <div className="app-host-bar">
          <strong className="truncate">{title || 'App'}</strong>
          <button className="btn sm" onClick={() => setFullscreen(false)}>
            <Icon name="x" />
            Exit full screen
          </button>
        </div>
      )}
      <iframe
        ref={frame}
        title={title || 'MCP App'}
        sandbox="allow-scripts allow-forms"
        srcDoc={srcDoc}
        style={fullscreen ? undefined : { height: Math.min(height, maxHeight) }}
      />
    </div>
  );
}

/**
 * The app of a tool, read from the server the way a host reads it (`resources/read` of its `ui://` uri), shown with
 * the input and the result of a call.
 */
export function ToolApp({ uri, tool, args, result, callTool, readResource, onMessage, onModelContext, onEvent }) {
  const [resource, setResource] = useState(null);
  const [error, setError] = useState(null);
  useEffect(() => {
    let live = true;
    readResource(uri)
      .then((r) => {
        const contents = (r && r.contents) || [];
        const html = contents.find((c) => typeof c.text === 'string');
        if (!live) return;
        if (!html) setError(new Error(`the server gave no html for ${uri}`));
        else setResource(html);
      })
      .catch((e) => live && setError(e));
    return () => {
      live = false;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [uri]);
  if (error) return <div className="alert error small">The app {uri} could not be read: {error.message}</div>;
  if (!resource) return <div className="faint small">Loading the app {uri}…</div>;
  return (
    <AppHost
      html={resource.text}
      meta={resource._meta}
      title={tool && (tool.title || tool.name)}
      tool={tool}
      toolInput={args}
      toolResult={result}
      callTool={callTool}
      readResource={readResource}
      onMessage={onMessage}
      onModelContext={onModelContext}
      onEvent={onEvent}
    />
  );
}
