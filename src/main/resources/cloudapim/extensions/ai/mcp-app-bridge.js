/*
 * MCP App bridge, served by Otoroshi MCP Studio.
 *
 * Talks to the host that shows the app (Claude, ChatGPT, VS Code, Goose, MCP Studio…) over the MCP Apps protocol
 * (JSON-RPC 2.0 through postMessage) and gives the app a small api:
 *
 *   mcpApp.onToolInput(args => …)       the arguments of the call the app shows
 *   mcpApp.onToolResult(result => …)    its result (content, structuredContent, isError)
 *   mcpApp.structured(result)           the structured content of a result, or its text parsed as json
 *   mcpApp.text(result)                 the text of a result
 *   mcpApp.callTool(name, args)         calls a tool of the server, through the host
 *   mcpApp.readResource(uri)            reads a resource of the server, through the host
 *   mcpApp.sendMessage(text)            posts a message in the conversation, as the user
 *   mcpApp.updateModelContext(content)  tells the model what the app shows
 *   mcpApp.openLink(url)                asks the host to open a link
 *   mcpApp.requestDisplayMode(mode)     'inline', 'fullscreen' or 'pip'
 *   mcpApp.onHostContextChanged(ctx => …), mcpApp.hostContext (theme, locale, display mode…)
 *
 * The theme of the host is applied to the document (`data-theme`, `color-scheme`, and the css variables the host
 * gives), and the size of the document is reported to the host as it changes.
 *
 * ChatGPT: an app written for the OpenAI Apps SDK (`window.openai`) runs in every host. Where ChatGPT gives
 * `window.openai`, the bridge leaves it as it is and keeps the state of the app there (`mcpApp.setWidgetState`);
 * elsewhere it gives a `window.openai` built on the MCP Apps protocol: toolInput, toolOutput, toolResponseMetadata,
 * widgetState, setWidgetState, callTool, sendFollowUpMessage, openExternal, requestDisplayMode, theme, locale,
 * displayMode, maxHeight, and the `openai:set_globals` event.
 */
(function () {
  if (window.mcpApp) return;
  var PROTOCOL_VERSION = '2026-01-26';
  var nextId = 1;
  var pending = {};
  var handlers = { input: [], partial: [], result: [], cancelled: [], context: [], teardown: [] };
  var state = { input: null, result: null, context: {}, host: null };

  function post(message) {
    message.jsonrpc = '2.0';
    window.parent.postMessage(message, '*');
  }
  function request(method, params) {
    var id = nextId++;
    return new Promise(function (resolve, reject) {
      pending[id] = { resolve: resolve, reject: reject };
      post({ id: id, method: method, params: params || {} });
    });
  }
  function notify(method, params) {
    post({ method: method, params: params || {} });
  }
  function emit(kind, value) {
    handlers[kind].forEach(function (cb) {
      try {
        cb(value);
      } catch (e) {
        console.error('[mcp-app]', e);
      }
    });
  }
  function on(kind, current) {
    return function (cb) {
      handlers[kind].push(cb);
      var value = current && current();
      if (value) cb(value);
      return api;
    };
  }
  function applyContext() {
    var ctx = state.context || {};
    var root = document.documentElement;
    if (ctx.theme) {
      root.setAttribute('data-theme', ctx.theme);
      root.style.colorScheme = ctx.theme;
    }
    var vars = ctx.styles && ctx.styles.variables;
    if (vars) {
      Object.keys(vars).forEach(function (name) {
        if (vars[name] != null) root.style.setProperty(name, vars[name]);
      });
    }
  }

  window.addEventListener('message', function (event) {
    if (event.source !== window.parent) return;
    var msg = event.data;
    if (!msg || msg.jsonrpc !== '2.0') return;
    if (msg.id != null && !msg.method) {
      var p = pending[msg.id];
      if (!p) return;
      delete pending[msg.id];
      if (msg.error) {
        var err = new Error(msg.error.message || 'error');
        err.code = msg.error.code;
        err.data = msg.error.data;
        p.reject(err);
      } else {
        p.resolve(msg.result);
      }
      return;
    }
    var params = msg.params || {};
    switch (msg.method) {
      case 'ui/notifications/tool-input':
        state.input = params.arguments || {};
        emit('input', state.input);
        break;
      case 'ui/notifications/tool-input-partial':
        emit('partial', params.arguments || {});
        break;
      case 'ui/notifications/tool-result':
        state.result = params;
        emit('result', state.result);
        break;
      case 'ui/notifications/tool-cancelled':
        emit('cancelled', params);
        break;
      case 'ui/notifications/host-context-changed':
        state.context = Object.assign({}, state.context, params);
        applyContext();
        emit('context', state.context);
        break;
      case 'ui/resource-teardown':
        emit('teardown', params);
        if (msg.id != null) post({ id: msg.id, result: {} });
        break;
      case 'ping':
        if (msg.id != null) post({ id: msg.id, result: {} });
        break;
      default:
        if (msg.id != null) post({ id: msg.id, error: { code: -32601, message: 'Method not found: ' + msg.method } });
    }
  });

  function textOf(result) {
    var r = result || state.result || {};
    return (r.content || [])
      .filter(function (c) {
        return c && c.type === 'text';
      })
      .map(function (c) {
        return c.text;
      })
      .join('\n');
  }

  var api = {
    get toolInput() {
      return state.input;
    },
    get toolResult() {
      return state.result;
    },
    get hostContext() {
      return state.context;
    },
    get hostInfo() {
      return state.host;
    },
    onToolInput: on('input', function () {
      return state.input;
    }),
    onToolInputPartial: on('partial'),
    onToolResult: on('result', function () {
      return state.result;
    }),
    onToolCancelled: on('cancelled'),
    onHostContextChanged: on('context'),
    onTeardown: on('teardown'),
    callTool: function (name, args) {
      return request('tools/call', { name: name, arguments: args || {} });
    },
    readResource: function (uri) {
      return request('resources/read', { uri: uri });
    },
    sendMessage: function (text) {
      return request('ui/message', { role: 'user', content: [{ type: 'text', text: String(text) }] });
    },
    updateModelContext: function (content) {
      var params = typeof content === 'string' ? { content: [{ type: 'text', text: content }] } : content || {};
      return request('ui/update-model-context', params);
    },
    openLink: function (url) {
      return request('ui/open-link', { url: String(url) });
    },
    requestDisplayMode: function (mode) {
      return request('ui/request-display-mode', { mode: mode });
    },
    log: function (level, data) {
      notify('notifications/message', { level: level || 'info', logger: 'mcp-app', data: data });
    },
    text: textOf,
    structured: function (result) {
      var r = result || state.result || {};
      if (r.structuredContent) return r.structuredContent;
      try {
        return JSON.parse(textOf(r));
      } catch (e) {
        return null;
      }
    },
  };
  // the state of the app between its renders: ChatGPT keeps it, other hosts for as long as the frame lives
  var widgetState = native() ? window.openai.widgetState || null : null;
  function native() {
    return !!(window.openai && !window.openai.__mcpStudioShim);
  }
  api.getWidgetState = function () {
    return native() ? window.openai.widgetState : widgetState;
  };
  api.setWidgetState = function (state) {
    widgetState = state;
    if (native() && typeof window.openai.setWidgetState === 'function') return window.openai.setWidgetState(state);
    notifyGlobals({ widgetState: state });
    return Promise.resolve();
  };

  window.mcpApp = api;

  // `window.openai` for the apps written for ChatGPT, where the host does not give it
  function notifyGlobals(globals) {
    if (native()) return;
    try {
      window.dispatchEvent(new CustomEvent('openai:set_globals', { detail: { globals: globals } }));
    } catch (e) {}
  }
  if (!window.openai) {
    var shim = {
      __mcpStudioShim: true,
      callTool: function (name, args) {
        return api.callTool(name, args);
      },
      sendFollowUpMessage: function (o) {
        return api.sendMessage((o && o.prompt) || '');
      },
      openExternal: function (o) {
        return api.openLink((o && o.href) || '');
      },
      requestDisplayMode: function (o) {
        return api.requestDisplayMode((o && o.mode) || 'inline');
      },
      setWidgetState: function (state) {
        return api.setWidgetState(state);
      },
      requestClose: function () {
        return Promise.resolve();
      },
      notifyIntrinsicHeight: function () {},
    };
    Object.defineProperties(shim, {
      toolInput: { enumerable: true, get: function () { return state.input; } },
      toolOutput: { enumerable: true, get: function () { return state.result ? state.result.structuredContent || null : null; } },
      toolResponseMetadata: { enumerable: true, get: function () { return state.result ? state.result._meta || null : null; } },
      widgetState: { enumerable: true, get: function () { return widgetState; } },
      theme: { enumerable: true, get: function () { return state.context.theme || 'light'; } },
      locale: { enumerable: true, get: function () { return state.context.locale || navigator.language; } },
      displayMode: { enumerable: true, get: function () { return state.context.displayMode || 'inline'; } },
      maxHeight: { enumerable: true, get: function () { return (state.context.containerDimensions || {}).maxHeight || null; } },
      safeArea: { enumerable: true, get: function () { return state.context.safeAreaInsets || { insets: { top: 0, bottom: 0, left: 0, right: 0 } }; } },
      userAgent: { enumerable: true, get: function () { return { device: { type: 'desktop' }, capabilities: { hover: true, touch: false } }; } },
    });
    window.openai = shim;
    handlers.input.push(function (args) { notifyGlobals({ toolInput: args }); });
    handlers.result.push(function (result) { notifyGlobals({ toolOutput: result.structuredContent || null, toolResponseMetadata: result._meta || null }); });
    handlers.context.push(function (ctx) { notifyGlobals({ theme: ctx.theme, locale: ctx.locale, displayMode: ctx.displayMode }); });
  }

  var lastWidth = 0;
  var lastHeight = 0;
  function reportSize() {
    var root = document.documentElement;
    var height = Math.ceil(Math.max(root.scrollHeight, document.body ? document.body.scrollHeight : 0));
    var width = Math.ceil(root.scrollWidth);
    if (height !== lastHeight || width !== lastWidth) {
      lastHeight = height;
      lastWidth = width;
      notify('ui/notifications/size-changed', { width: width, height: height });
    }
  }
  function watchSize() {
    reportSize();
    if (window.ResizeObserver) new ResizeObserver(reportSize).observe(document.body || document.documentElement);
    else setInterval(reportSize, 500);
  }

  api.ready = request('ui/initialize', {
    protocolVersion: PROTOCOL_VERSION,
    appInfo: { name: document.title || 'mcp-app', version: '1.0.0' },
    appCapabilities: { availableDisplayModes: ['inline', 'fullscreen'] },
  }).then(function (res) {
    res = res || {};
    state.host = res.hostInfo || null;
    state.context = res.hostContext || {};
    applyContext();
    emit('context', state.context);
    notify('ui/notifications/initialized', {});
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', watchSize);
    else watchSize();
    return res;
  });
})();
