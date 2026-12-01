import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';
import path from 'node:path';

// The bundle is served by the extension asset route and mounted by the html page returned by the
// `/extensions/cloud-apim/ai-studio` backoffice route (see studio/studio.scala). The build output goes
// in the extension resources, and is not committed: `mise run studio:build` before `sbt assembly`.
// MCP Studio is a second entry of the same build (src/mcp/main.jsx), served by the extension at
// `/extensions/cloud-apim/mcp-studio` (see studio/mcpstudio.scala). On the dev server its pages get mcp.html.
const MCP_STUDIO_PATH = '/extensions/cloud-apim/mcp-studio';
const mcpStudioDevPages = {
  name: 'mcp-studio-dev-pages',
  configureServer(server) {
    server.middlewares.use((req, res, next) => {
      const url = req.url || '';
      const page = url === MCP_STUDIO_PATH || url.startsWith(`${MCP_STUDIO_PATH}/`) || url.startsWith(`${MCP_STUDIO_PATH}?`);
      if (page && (req.headers.accept || '').includes('text/html')) req.url = '/mcp.html';
      next();
    });
  },
};

export default defineConfig(({ command, mode }) => {
  const env = loadEnv(mode, process.cwd(), '');
  const otoroshi = env.VITE_OTOROSHI_URL || 'http://otoroshi.oto.tools:9999';
  return {
    plugins: [react(), mcpStudioDevPages],
    base: command === 'build' ? '/extensions/assets/cloud-apim/extensions/ai-extension/studio/' : '/',
    build: {
      outDir: path.resolve(import.meta.dirname, '../../src/main/resources/cloudapim/extensions/ai/studio'),
      emptyOutDir: true,
      manifest: 'manifest.json',
      assetsInlineLimit: 0,
      rollupOptions: {
        // the manifest keys are these paths: `src/main.jsx` for AI Studio, `src/mcp/main.jsx` for MCP Studio
        input: {
          main: path.resolve(import.meta.dirname, 'src/main.jsx'),
          mcp: path.resolve(import.meta.dirname, 'src/mcp/main.jsx'),
        },
      },
    },
    server: {
      // open http://studio-dev.oto.tools:5173/extensions/cloud-apim/ai-studio: the otoroshi session
      // cookie is set on `.oto.tools` so the proxied api calls are authenticated
      host: '127.0.0.1',
      port: 5173,
      strictPort: true,
      allowedHosts: ['.oto.tools'],
      proxy: Object.fromEntries(
        ['/bo/api', '/extensions/cloud-apim/extensions', '/extensions/assets'].map((prefix) => [
          prefix,
          {
            target: otoroshi,
            changeOrigin: true,
            // the backoffice rejects writes coming from another origin
            configure: (proxy) =>
              proxy.on('proxyReq', (proxyReq) => {
                if (proxyReq.getHeader('origin')) proxyReq.setHeader('origin', otoroshi);
                if (proxyReq.getHeader('referer')) proxyReq.setHeader('referer', `${otoroshi}/bo/dashboard`);
              }),
          },
        ])
      ),
    },
  };
});
