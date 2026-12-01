import { useCan, useWorkspace } from '../App';
import { Empty, ErrorAlert, Loading, PageHeader, Select, useAsync } from '../../components/ui';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';
import { Link, useQueryState } from '../../lib/router';
import { ServerPlayground } from '../components/playground';

// The playground of the servers of the workspace, a server picked at the top: the tools of each called one by one,
// as a client calls them
export function PlaygroundPage() {
  const { workspace } = useWorkspace();
  const can = useCan();
  const [query, setQuery] = useQueryState();
  const servers = useAsync(() => backend.run('servers.list', workspace.id), [workspace.id]);
  const list = servers.data || [];
  const server = list.find((s) => s.id === query.server) || list[0] || null;
  return (
    <div className="content wide">
      <PageHeader title="Playground" description="What a client sees of a server, and its tools called one by one, for real.">
        {list.length > 0 && (
          <>
            <Select value={server ? server.id : ''} onChange={(sid) => setQuery({ server: sid })} options={list.map((s) => ({ value: s.id, label: s.name }))} />
            {server && (
              <Link className="btn" to={`/workspaces/${workspace.id}/servers/${server.id}`}>
                <Icon name="server" />
                Open the server
              </Link>
            )}
          </>
        )}
      </PageHeader>
      <ErrorAlert error={servers.error} />
      {servers.loading && !servers.data && <Loading />}
      {servers.data && list.length === 0 && (
        <div className="card">
          <Empty title="No server to try">Create a server first: its tools show up here, ready to call.</Empty>
        </div>
      )}
      {server && !can('chat:use') && <div className="alert info">You can read this workspace, not call its servers.</div>}
      {server && can('chat:use') && <ServerPlayground key={server.id} workspace={workspace} server={server} />}
    </div>
  );
}
