import { createContext, useContext, useEffect, useMemo } from 'react';
import { Topbar, WORKSPACE_PAGES, WorkspaceSidebar } from './components/layout';
import { ConfirmProvider, Empty, ErrorAlert, Loading, ToastProvider, useAsync } from '../components/ui';
import { matchPath, RouterProvider, useRouter } from '../lib/router';
import { useTheme } from '../lib/theme';
import { backend } from '../lib/backend';
import { platform } from '../lib/platform';
import { WorkspacesPage } from './pages/Workspaces';
import { OverviewPage } from './pages/Overview';
import { SettingsPage } from './pages/Settings';
import { ServersPage } from './pages/Servers';
import { ServerPage } from './pages/Server';
import { SourcesPage } from './pages/Sources';
import { KeysPage } from './pages/Keys';
import { FunctionsPage } from './pages/Functions';
import { PromptsPage } from './pages/Prompts';
import { AppsPage } from './pages/Apps';
import { ChatPage } from './pages/Chat';
import { PlaygroundPage } from './pages/Playground';
import { IdentityPage } from './pages/Identity';
import { ActivityPage, activityTab } from './pages/Observe';
import { AuditPage } from './pages/Audit';
import { ReportPage } from './pages/Report';
import { AlertsPage } from './pages/Alerts';
import { UptimePage } from './pages/Uptime';

const StudioContext = createContext(null);
export const useStudio = () => useContext(StudioContext);

const WorkspaceContext = createContext(null);
export const useWorkspace = () => useContext(WorkspaceContext);

// what the signed-in user can do on the current workspace (the pages hide what they cannot, the api refuses it)
export function useCan() {
  const { workspace } = useWorkspace();
  return (permission) => platform.can(permission, workspace);
}

function NotAllowed() {
  return (
    <div className="content">
      <div className="card">
        <Empty title="Insufficient access">Your rights on this workspace do not give access to this page.</Empty>
      </div>
    </div>
  );
}

// the pages of a workspace, by the id of their menu entry
export const PAGES = {
  overview: OverviewPage,
  servers: ServersPage,
  sources: SourcesPage,
  keys: KeysPage,
  functions: FunctionsPage,
  prompts: PromptsPage,
  apps: AppsPage,
  chat: ChatPage,
  playground: PlaygroundPage,
  identity: IdentityPage,
  activity: ActivityPage,
  // the dashboards are tabs of the activity now: their former pages open their tab
  'tool-stats': activityTab('tools'),
  consumers: activityTab('consumers'),
  upstreams: activityTab('upstreams'),
  gateway: activityTab('gateway'),
  security: activityTab('security'),
  audit: AuditPage,
  report: ReportPage,
  alerts: AlertsPage,
  uptime: UptimePage,
  settings: SettingsPage,
};

// the pages of an item of a page (`/workspaces/:id/servers/:sid`)
const ITEM_PAGES = {
  servers: ServerPage,
  apps: AppsPage,
  functions: FunctionsPage,
  prompts: PromptsPage,
};

function WorkspaceShell({ wsId, page, sub }) {
  const studio = useStudio();
  const { navigate } = useRouter();
  const ws = useAsync(() => backend.run('workspace.get', wsId), [wsId]);

  useEffect(() => {
    if (ws.error && ws.error.status === 404) navigate('/', { replace: true });
  }, [ws.error, navigate]);

  const value = useMemo(
    () => ({
      workspace: ws.data,
      info: studio.info,
      reload: () => {
        ws.reload();
        studio.reloadWorkspaces();
      },
    }),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [ws.data, studio.info]
  );

  if (!ws.data) {
    return <div className="content">{ws.loading ? <Loading /> : <ErrorAlert error={ws.error} />}</div>;
  }

  const own = WORKSPACE_PAGES.find((p) => p.id === page);
  const allowed = !own || !own.permission || platform.can(own.permission, ws.data);
  const Page = (sub && ITEM_PAGES[page]) || PAGES[page] || OverviewPage;
  return (
    <WorkspaceContext.Provider value={value}>
      <div className="shell">
        <WorkspaceSidebar workspace={ws.data} workspaces={studio.workspaces} page={PAGES[page] ? page : 'overview'} />
        {!allowed ? <NotAllowed /> : <Page key={`${wsId}-${page}-${sub || ''}`} sub={sub} />}
      </div>
    </WorkspaceContext.Provider>
  );
}

function Root() {
  const theme = useTheme();
  const { path } = useRouter();
  const workspaces = useAsync(() => backend.workspaces.list(), []);
  // what the extension offers around the studio (the Threat Studio, the exposure of the servers)
  const info = useAsync(() => backend.info(), []);

  const wsMatch = matchPath('/workspaces/:id/:page/:sub', path) || matchPath('/workspaces/:id/:page', path) || matchPath('/workspaces/:id', path);
  const currentWorkspace = wsMatch && workspaces.data ? workspaces.data.find((w) => w.id === wsMatch.id) : null;

  const studio = useMemo(
    () => ({ workspaces: workspaces.data || [], reloadWorkspaces: workspaces.reload, theme: theme.theme, info: info.data || {} }),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [workspaces.data, theme.theme, info.data]
  );

  return (
    <StudioContext.Provider value={studio}>
      <Topbar theme={theme} currentWorkspace={currentWorkspace} />
      {wsMatch ? (
        <WorkspaceShell wsId={wsMatch.id} page={wsMatch.page || 'overview'} sub={wsMatch.sub} />
      ) : (
        <WorkspacesPage loading={workspaces.loading} error={workspaces.error} />
      )}
    </StudioContext.Provider>
  );
}

export function App() {
  return (
    <ToastProvider>
      <ConfirmProvider>
        <RouterProvider>
          <Root />
        </RouterProvider>
      </ConfirmProvider>
    </ToastProvider>
  );
}
