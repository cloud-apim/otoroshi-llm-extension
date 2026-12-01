import '@fontsource-variable/plus-jakarta-sans';
import '../styles/app.css';
import './styles/mcp.css';
import { createRoot } from 'react-dom/client';
import { bootstrap, loadBootstrap } from '../lib/bootstrap';
import { installBackend } from '../lib/backend';
import { installPlatform } from '../lib/platform';
import { mcpBackend } from './lib/backend';

// MCP Studio: the second studio of the extension, built with AI Studio (one bundle, shared components) and served
// at its own base path (see studio/mcpstudio.scala)
loadBootstrap({ global: '__MCP_STUDIO__', url: '/extensions/cloud-apim/extensions/ai-extension/mcp-studio/bootstrap' }).then(async () => {
  installBackend(mcpBackend());
  installPlatform({ edition: 'oss', experimental: true, links: { admin: bootstrap.adminUrl } });
  const { App } = await import('./App');
  createRoot(document.getElementById('root')).render(<App />);
});
