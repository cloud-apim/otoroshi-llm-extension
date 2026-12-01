import { useEffect, useState } from 'react';
import { useStudio } from '../App';
import { Badge, Empty, ErrorAlert, Field, Loading, Modal, PageHeader, Select, TextInput, useToast } from '../../components/ui';
import { useRouter } from '../../lib/router';
import { backend } from '../../lib/backend';
import { currentTenant } from '../../lib/bootstrap';
import { Icon } from '../../components/icons';

function loadOrganizations() {
  return backend.workspaces
    .organizations()
    .then((list) => (Array.isArray(list) ? list.filter((o) => o && o.id) : []))
    .catch(() => []);
}

export function NewWorkspaceModal({ onClose }) {
  const studio = useStudio();
  const toast = useToast();
  const { navigate } = useRouter();
  const [name, setName] = useState('');
  const [description, setDescription] = useState('');
  const [saving, setSaving] = useState(false);
  const [organizations, setOrganizations] = useState([]);
  const [organization, setOrganization] = useState('');

  useEffect(() => {
    let alive = true;
    loadOrganizations().then((list) => {
      if (!alive) return;
      setOrganizations(list);
      setOrganization((list.find((o) => o.id === currentTenant()) || list[0] || {}).id || '');
    });
    return () => {
      alive = false;
    };
  }, []);

  const create = () => {
    setSaving(true);
    backend.workspaces
      .create({ name, description, ...(organization ? { organization } : {}) })
      .then((ws) => {
        toast.success('Workspace created');
        studio.reloadWorkspaces();
        onClose();
        navigate(`/workspaces/${ws.id}/overview`);
      })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };

  return (
    <Modal
      open
      onClose={onClose}
      title="New workspace"
      footer={
        <>
          <button className="btn" onClick={onClose}>
            Cancel
          </button>
          <button className="btn primary" disabled={!name.trim() || saving} onClick={create}>
            {saving ? 'Creating…' : 'Create'}
          </button>
        </>
      }
    >
      {organizations.length > 1 && (
        <Field label="Organization">
          <Select value={organization} onChange={setOrganization} options={organizations.map((o) => ({ value: o.id, label: o.name || o.id }))} />
        </Field>
      )}
      <Field label="Name">
        <TextInput value={name} onChange={setName} placeholder="Customer support tools" autoFocus />
      </Field>
      <Field label="Description">
        <TextInput value={description} onChange={setDescription} placeholder="What the MCP servers of this workspace are for" />
      </Field>
    </Modal>
  );
}

export function WorkspacesPage({ loading, error }) {
  const studio = useStudio();
  const { navigate } = useRouter();
  const [creating, setCreating] = useState(false);
  const workspaces = studio.workspaces;
  const organizations = new Set(workspaces.map((ws) => ws.tenant)).size > 1;

  return (
    <div className="content">
      <PageHeader title="Workspaces" description="A workspace gathers the MCP servers of a team, with the sources, functions, apps, keys and identity providers they share.">
        <button className="btn primary" onClick={() => setCreating(true)}>
          New workspace
        </button>
      </PageHeader>
      <ErrorAlert error={error} />
      {loading && workspaces.length === 0 && <Loading />}
      {!loading && workspaces.length === 0 && !error && (
        <div className="card">
          <Empty
            title="No workspace yet"
            action={
              <button className="btn primary" onClick={() => setCreating(true)}>
                Create your first workspace
              </button>
            }
          >
            Proxy an MCP server you already run, assemble several into one, or build your own from your APIs, then publish it
            behind authentication, with its audit trail and its dashboards.
          </Empty>
        </div>
      )}
      <div className="grid cols-2">
        {workspaces.map((ws) => (
          <div key={ws.id} className="card clickable" onClick={() => navigate(`/workspaces/${ws.id}/overview`)}>
            <div className="card-title">
              <h2 className="truncate">{ws.name}</h2>
              <Badge kind={ws.servers > 0 ? 'positive' : ''} dot>
                {ws.servers === 1 ? '1 server' : `${ws.servers || 0} servers`}
              </Badge>
            </div>
            <div className="muted" style={{ marginBottom: 10 }}>
              {ws.description || 'No description'}
            </div>
            <div className="row faint small" style={{ gap: 6 }}>
              <Icon name="server" />
              <span className="truncate">{(ws.server_names || []).join(', ') || 'No server yet'}</span>
            </div>
            {organizations && (
              <div className="muted truncate" style={{ marginTop: 6 }}>
                {ws.tenant}
              </div>
            )}
          </div>
        ))}
      </div>
      {creating && <NewWorkspaceModal onClose={() => setCreating(false)} />}
    </div>
  );
}
