import { bootstrap } from '../../lib/bootstrap';
import { platform } from '../../lib/platform';
import { initials } from '../../lib/format';
import { Link, useRouter } from '../../lib/router';
import { Icon } from '../../components/icons';
import cloudApimLogo from '../../assets/cloud-apim-logo.svg';
import { ThemeMenu } from './theme';

// The menu of a workspace, by section, each page with the permission (or one of the permissions) it needs. Pages
// are added here as they exist: a link never leads to a placeholder.
export const MENU = [
  {
    label: null,
    pages: [{ id: 'overview', label: 'Overview', icon: 'grid', permission: 'workspace:read' }],
  },
  {
    label: 'Build',
    pages: [
      { id: 'servers', label: 'Servers', icon: 'server', permission: 'config:read' },
      { id: 'sources', label: 'Sources', icon: 'database', permission: 'config:read' },
      { id: 'functions', label: 'Functions', icon: 'code', permission: 'config:read' },
      { id: 'apps', label: 'Apps', icon: 'layout', permission: 'config:read' },
      { id: 'keys', label: 'API keys', icon: 'key', permission: 'config:read' },
      { id: 'identity', label: 'Identity', icon: 'lock', permission: 'config:read' },
    ],
  },
  {
    label: 'Test',
    pages: [
      { id: 'chat', label: 'Chat', icon: 'message', permission: 'chat:use' },
      { id: 'playground', label: 'Playground', icon: 'play', permission: 'chat:use' },
    ],
  },
  {
    label: 'Observe',
    pages: [
      { id: 'activity', label: 'Activity', icon: 'chart', permission: 'activity:read' },
      { id: 'tool-stats', label: 'Tools', icon: 'wrench', permission: 'activity:read' },
      { id: 'consumers', label: 'Clients & users', icon: 'users', permission: 'activity:read' },
      { id: 'upstreams', label: 'Upstreams', icon: 'layers', permission: 'activity:read' },
      { id: 'gateway', label: 'Gateway', icon: 'route', permission: 'activity:read' },
      { id: 'security', label: 'Security', icon: 'shield', permission: 'activity:read' },
      { id: 'audit', label: 'Audit trail', icon: 'list', permission: 'audit:read' },
      { id: 'uptime', label: 'Uptime', icon: 'activity', permission: 'activity:read' },
      { id: 'alerts', label: 'Alerts', icon: 'bell', permission: 'activity:read' },
      { id: 'report', label: 'Report', icon: 'fileText', permission: 'activity:read' },
    ],
  },
  {
    label: null,
    pages: [{ id: 'settings', label: 'Settings', icon: 'settings', permission: 'config:read' }],
  },
];

export const WORKSPACE_PAGES = MENU.flatMap((s) => s.pages);

export function menuOf(workspace) {
  return MENU.map((s) => ({ ...s, pages: s.pages.filter((p) => !p.permission || platform.can(p.permission, workspace)) })).filter((s) => s.pages.length > 0);
}

export function Topbar({ theme, currentWorkspace }) {
  const user = bootstrap.user;
  return (
    <header className="topbar">
      <Link to="/" className="brand" title="MCP Studio, by Cloud APIM">
        <img className="brand-mark" src={cloudApimLogo} alt="Cloud APIM" />
        MCP Studio
      </Link>
      {bootstrap.config && bootstrap.config.environment && (
        <span className="badge info env-badge" title="The environment of this Otoroshi">
          {bootstrap.config.environment}
        </span>
      )}
      {platform.experimental && (
        <span className="badge warning experimental" title="MCP Studio is experimental and may change in future releases">
          Experimental
        </span>
      )}
      <div className="grow" />
      <nav>
        <Link to="/">Workspaces</Link>
        <a href="https://cloud-apim.github.io/otoroshi-llm-extension/docs/mcp-studio" target="_blank" rel="noreferrer">
          Docs
        </a>
      </nav>
      <ThemeMenu theme={theme} />
      {platform.links.admin && (
        <a className="btn sm" href={platform.links.admin} title="Back to the Otoroshi admin console">
          <Icon name="arrowLeft" />
          Back to Otoroshi
        </a>
      )}
      <div className="user" title={currentWorkspace ? `${user.email} in ${currentWorkspace.name}` : user.email}>
        <span className="avatar">{initials(user.name || user.email)}</span>
        <span className="truncate" style={{ maxWidth: 140 }}>
          {user.name || user.email}
        </span>
      </div>
    </header>
  );
}

export function WorkspaceSidebar({ workspace, workspaces, page }) {
  const { navigate } = useRouter();
  return (
    <aside className="sidebar">
      <Link to="/" className="navlink muted">
        <Icon name="arrowLeft" />
        Back to Workspaces
      </Link>
      <select className="ws-switch" value={workspace.id} onChange={(e) => navigate(`/workspaces/${e.target.value}/${page || 'overview'}`)}>
        {(workspaces && workspaces.length ? workspaces : [workspace]).map((ws) => (
          <option key={ws.id} value={ws.id}>
            {ws.name}
          </option>
        ))}
      </select>
      {menuOf(workspace).map((section, idx) => (
        <div className="section" key={section.label || `s${idx}`}>
          {section.label && <div className="label">{section.label}</div>}
          {section.pages.map((p) => (
            <Link key={p.id} to={`/workspaces/${workspace.id}/${p.id}`} className={`navlink ${page === p.id ? 'active' : ''}`}>
              <Icon name={p.icon} />
              {p.label}
            </Link>
          ))}
        </div>
      ))}
    </aside>
  );
}
