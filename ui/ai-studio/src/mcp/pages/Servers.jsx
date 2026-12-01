import { useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Empty, ErrorAlert, Field, Loading, Modal, PageHeader, Select, TextInput, useAsync, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';
import { useRouter } from '../../lib/router';
import { slugify } from '../../lib/ids';
import { SourceFields, emptySource } from './Sources';

const STARTS = [
  { value: 'proxy', label: 'Proxy an MCP server', icon: 'globe', text: 'Put a server you already run behind the gateway: authentication, audit, security, dashboards.' },
  { value: 'assemble', label: 'Assemble sources', icon: 'layers', text: 'One server out of several: the tools of each source, renamed or prefixed so they never collide.' },
  { value: 'scratch', label: 'Start from scratch', icon: 'code', text: 'An empty server you fill with functions: HTTP calls, JavaScript, workflows, your Otoroshi routes.' },
];

/**
 * A new server, from one of three starting points. Proxying probes the upstream first and creates its source with
 * the server.
 */
export function NewServerModal({ onClose }) {
  const { workspace, reload, info } = useWorkspace();
  const toast = useToast();
  const { navigate } = useRouter();
  const [start, setStart] = useState('proxy');
  const [name, setName] = useState('');
  const [slug, setSlug] = useState('');
  const [source, setSource] = useState(emptySource());
  const [picked, setPicked] = useState([]);
  const [probe, setProbe] = useState(null);
  const [saving, setSaving] = useState(false);
  const sources = useAsync(() => backend.run('sources.list', workspace.id), [workspace.id]);
  const c = (info && info.config) || {};
  const finalSlug = slugify(slug || name);

  const probeIt = () => {
    setProbe({ loading: true });
    backend.run('sources.probe', workspace.id, { body: source }).then(setProbe).catch((e) => setProbe({ ok: false, error: e.message }));
  };

  const create = async () => {
    setSaving(true);
    try {
      let serverSources = [];
      if (start === 'proxy') {
        const created = await backend.run('sources.create', workspace.id, { body: { ...source, name: source.name || name } });
        serverSources = [{ id: created.id }];
      } else if (start === 'assemble') {
        serverSources = picked.map((id) => ({ id }));
      }
      const server = await backend.run('servers.create', workspace.id, { body: { name, slug: finalSlug, sources: serverSources } });
      toast.success('Server created');
      reload();
      onClose();
      navigate(`/workspaces/${workspace.id}/servers/${server.id}`);
    } catch (e) {
      toast.error(e);
    } finally {
      setSaving(false);
    }
  };

  const ready = name.trim() && (start !== 'proxy' || source.url.trim()) && (start !== 'assemble' || picked.length > 0);

  return (
    <Modal
      open
      onClose={onClose}
      title="New server"
      size="wide"
      footer={
        <>
          <button className="btn" onClick={onClose}>
            Cancel
          </button>
          <button className="btn primary" disabled={!ready || saving} onClick={create}>
            {saving ? 'Creating…' : 'Create the server'}
          </button>
        </>
      }
    >
      <div className="starts">
        {STARTS.map((s) => (
          <button key={s.value} className={`start ${start === s.value ? 'active' : ''}`} onClick={() => setStart(s.value)}>
            <Icon name={s.icon} size={20} />
            <strong>{s.label}</strong>
            <span className="muted small">{s.text}</span>
          </button>
        ))}
      </div>
      <div className="grid cols-2">
        <Field label="Name">
          <TextInput value={name} onChange={setName} placeholder="Support tools" autoFocus />
        </Field>
        <Field label={c.exposure === 'path' ? 'Path' : 'Subdomain'} hint="Lowercase letters, digits and hyphens. Empty: derived from the name.">
          <TextInput value={slug} onChange={(v) => setSlug(v.toLowerCase())} placeholder={slugify(name) || 'support-tools'} />
        </Field>
      </div>
      {finalSlug && (
        <Field label="Address of the new server" hint="Where your clients will connect: given by the gateway, nothing to type.">
          <div className="readonly mono">{`${c.public_scheme || 'https'}://${c.exposure === 'path' ? `${c.domain}/${finalSlug}` : `${finalSlug}.${c.domain}`}${c.public_port || ''}/mcp`}</div>
        </Field>
      )}
      {start === 'proxy' && (
        <div className="stack">
          <SourceFields
            value={source}
            onChange={setSource}
            kinds={['mcp']}
            urlLabel="MCP server to proxy"
            urlHint="The MCP endpoint of the server you already run, which the gateway calls. Nothing to proxy? Start from scratch."
          />
          <div className="row">
            <button className="btn" disabled={!source.url.trim() || (probe && probe.loading)} onClick={probeIt}>
              <Icon name="play" />
              {probe && probe.loading ? 'Connecting…' : 'Test the connection'}
            </button>
            {probe && probe.ok === true && <Badge kind="positive">{probe.tools.length} tools found</Badge>}
            {probe && probe.ok === false && <Badge kind="negative">Unreachable</Badge>}
          </div>
          {probe && probe.ok === false && <div className="alert error">{probe.error}</div>}
        </div>
      )}
      {start === 'assemble' && (
        <Field label="Sources" hint="Prefixes and the tools kept are set on the server once created.">
          {sources.loading ? (
            <Loading />
          ) : (sources.data || []).length === 0 ? (
            <div className="muted">No source yet: create some in Sources, or proxy a first server.</div>
          ) : (
            <div className="checks">
              {(sources.data || []).map((s) => (
                <label key={s.id} className="check">
                  <input type="checkbox" checked={picked.includes(s.id)} onChange={(e) => setPicked(e.target.checked ? [...picked, s.id] : picked.filter((x) => x !== s.id))} />
                  {s.name} <span className="faint small mono">{s.url}</span>
                </label>
              ))}
            </div>
          )}
        </Field>
      )}
    </Modal>
  );
}

export function ServersPage() {
  const { workspace } = useWorkspace();
  const can = useCan();
  const { navigate } = useRouter();
  const [creating, setCreating] = useState(false);
  const servers = useAsync(() => backend.run('servers.list', workspace.id), [workspace.id]);
  const publications = useAsync(() => backend.run('publications.list', workspace.id).catch(() => []), [workspace.id]);
  const list = servers.data || [];
  // the part of each server in a publication (the store, the next version, the previous one)
  const roles = {};
  (publications.data || []).forEach((p) => {
    if (p.live) roles[p.live.id] = { kind: 'positive', label: `Store · v${p.live.version || 1}` };
    if (p.candidate) roles[p.candidate.id] = { kind: 'info', label: `Review · v${p.candidate.version}` };
    if (p.previous) roles[p.previous.id] = { kind: 'warning', label: `Previous · v${p.previous.version}` };
  });
  return (
    <div className="content">
      <PageHeader title="Servers" description="What your assistants connect to. Each server has its URL, its authentication and its tools.">
        {can('config:write') && (
          <button className="btn primary" onClick={() => setCreating(true)}>
            <Icon name="plus" />
            New server
          </button>
        )}
      </PageHeader>
      <ErrorAlert error={servers.error} />
      {servers.loading && !servers.data && <Loading />}
      {servers.data && list.length === 0 && (
        <div className="card">
          <Empty
            title="No server yet"
            action={
              can('config:write') ? (
                <button className="btn primary" onClick={() => setCreating(true)}>
                  Create your first server
                </button>
              ) : null
            }
          >
            Proxy an MCP server you already run, assemble several, or start from scratch with your own functions.
          </Empty>
        </div>
      )}
      <div className="grid cols-2">
        {list.map((s) => (
          <div key={s.id} className="card clickable" onClick={() => navigate(`/workspaces/${workspace.id}/servers/${s.id}`)}>
            <div className="card-title">
              <h2 className="truncate">{s.name}</h2>
              <div className="row">
                {roles[s.id] && <Badge kind={roles[s.id].kind}>{roles[s.id].label}</Badge>}
                <Badge kind={s.auth.mode === 'oauth' ? 'info' : ''}>{s.auth.mode === 'oauth' ? 'OAuth2' : s.auth.mode === 'public' ? 'Public' : 'API keys'}</Badge>
                {s.enabled ? (
                  <Badge kind="positive" dot>
                    Live
                  </Badge>
                ) : (
                  <Badge dot>Disabled</Badge>
                )}
              </div>
            </div>
            <div className="muted" style={{ marginBottom: 10 }}>
              {s.description || `${s.sources.length} source${s.sources.length === 1 ? '' : 's'}, ${s.functions.length} function${s.functions.length === 1 ? '' : 's'}`}
            </div>
            <div className="mono truncate">{s.url}</div>
          </div>
        ))}
      </div>
      {creating && <NewServerModal onClose={() => { setCreating(false); servers.reload(); }} />}
    </div>
  );
}

export function useServers(workspace) {
  return useAsync(() => backend.run('servers.list', workspace.id), [workspace.id]);
}

export function ServerSelect({ workspace, value, onChange }) {
  const servers = useServers(workspace);
  return <Select value={value || ''} onChange={onChange} options={(servers.data || []).map((s) => ({ value: s.id, label: s.name }))} placeholder="Pick a server" />;
}
