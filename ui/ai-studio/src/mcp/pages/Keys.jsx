import { useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Checks, CopyButton, Empty, ErrorAlert, Field, LinesInput, Loading, Modal, PageHeader, TextInput, useAsync, useConfirm, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';
import { fmtDate } from '../../lib/format';

function SecretOnce({ apikey, onClose }) {
  return (
    <Modal
      open
      onClose={onClose}
      title="Your API key"
      footer={
        <button className="btn primary" onClick={onClose}>
          Done
        </button>
      }
    >
      <div className="alert warning">Copy it now: it is the credential of the clients of your servers.</div>
      <Field label="Bearer">
        <div className="readonly mono row between">
          <span className="truncate">{apikey.bearer || `${apikey.client_id}:${apikey.client_secret}`}</span>
          <CopyButton text={apikey.bearer || `${apikey.client_id}:${apikey.client_secret}`} />
        </div>
      </Field>
      <div className="grid cols-2">
        <Field label="Client id">
          <div className="readonly mono">{apikey.client_id}</div>
        </Field>
        <Field label="Client secret">
          <div className="readonly mono row between">
            <span className="truncate">{apikey.client_secret}</span>
            <CopyButton text={apikey.client_secret} />
          </div>
        </Field>
      </div>
    </Modal>
  );
}

function KeyModal({ apikey, servers, onClose }) {
  const { workspace } = useWorkspace();
  const toast = useToast();
  const [name, setName] = useState(apikey ? apikey.name : '');
  const [description, setDescription] = useState(apikey ? apikey.description : '');
  const [picked, setPicked] = useState(apikey ? apikey.servers : servers.map((s) => s.id));
  const [scopes, setScopes] = useState(apikey ? apikey.scopes : []);
  const [validUntil, setValidUntil] = useState(apikey && apikey.valid_until ? apikey.valid_until.substring(0, 10) : '');
  const [saving, setSaving] = useState(false);
  const save = () => {
    setSaving(true);
    const body = { name, description, servers: picked, scopes, valid_until: validUntil || null };
    const op = apikey ? backend.run('keys.update', workspace.id, { kid: apikey.client_id, body }) : backend.run('keys.create', workspace.id, { body });
    op.then((saved) => onClose(saved, !apikey))
      .catch(toast.error)
      .finally(() => setSaving(false));
  };
  return (
    <Modal
      open
      onClose={() => onClose(null)}
      title={apikey ? apikey.name : 'New API key'}
      footer={
        <>
          <button className="btn" onClick={() => onClose(null)}>
            Cancel
          </button>
          <button className="btn primary" disabled={!name.trim() || saving} onClick={save}>
            {saving ? 'Saving…' : apikey ? 'Save' : 'Create'}
          </button>
        </>
      }
    >
      <Field label="Name">
        <TextInput value={name} onChange={setName} placeholder="Claude for the support team" autoFocus />
      </Field>
      <Field label="Description">
        <TextInput value={description} onChange={setDescription} />
      </Field>
      <Field label="Servers" hint="The servers protected by API keys this key can call.">
        {servers.length === 0 ? <div className="muted">No server protected by API keys yet.</div> : <Checks options={servers.map((s) => ({ value: s.id, label: s.name }))} value={picked} onChange={setPicked} />}
      </Field>
      <Field label="Scopes" hint="One per line: the tools a server reserves to some scopes are offered to the keys that carry them.">
        <LinesInput value={scopes} onChange={setScopes} placeholder="tickets:write" />
      </Field>
      <Field label="Expires on" hint="Empty: never.">
        <input className="input" type="date" value={validUntil} onChange={(e) => setValidUntil(e.target.value)} />
      </Field>
    </Modal>
  );
}

export function KeysPage() {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const confirm = useConfirm();
  const [editing, setEditing] = useState(null);
  const [revealed, setRevealed] = useState(null);
  const keys = useAsync(() => backend.run('keys.list', workspace.id), [workspace.id]);
  const servers = useAsync(() => backend.run('servers.list', workspace.id), [workspace.id]);
  const keyed = (servers.data || []).filter((s) => s.auth.mode === 'apikey');
  const nameOf = (sid) => ((servers.data || []).find((s) => s.id === sid) || {}).name || sid;
  const list = keys.data || [];
  const manage = can('keys:manage');

  const reset = (k) =>
    confirm({ title: `Reset the secret of ${k.name}?`, message: 'The clients using it stop working until they get the new one.', danger: true, confirmLabel: 'Reset' }).then(
      (ok) => ok && backend.run('keys.resetSecret', workspace.id, { kid: k.client_id }).then((fresh) => { setRevealed(fresh); keys.reload(); }).catch(toast.error)
    );
  const remove = (k) =>
    confirm({ title: `Delete ${k.name}?`, message: 'The clients using it are refused from now on.', danger: true, confirmLabel: 'Delete' }).then(
      (ok) => ok && backend.run('keys.delete', workspace.id, { kid: k.client_id }).then(() => keys.reload()).catch(toast.error)
    );

  return (
    <div className="content">
      <PageHeader title="API keys" description="The credentials of the clients of the servers protected by API keys.">
        {manage && (
          <button className="btn primary" onClick={() => setEditing('new')}>
            <Icon name="plus" />
            New API key
          </button>
        )}
      </PageHeader>
      <ErrorAlert error={keys.error} />
      {keys.loading && !keys.data && <Loading />}
      {keys.data && list.length === 0 && (
        <div className="card">
          <Empty title="No API key yet">Create one per client (an assistant, an app, a teammate) so its usage is followed on its own.</Empty>
        </div>
      )}
      {list.length > 0 && (
        <div className="card">
          <table className="table">
            <thead>
              <tr>
                <th>Name</th>
                <th>Servers</th>
                <th>Scopes</th>
                <th>Expires</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {list.map((k) => (
                <tr key={k.client_id}>
                  <td>
                    <strong>{k.name}</strong>
                    <div className="faint small mono">{k.client_id}</div>
                  </td>
                  <td>{k.servers.length ? k.servers.map(nameOf).join(', ') : <span className="faint">none</span>}</td>
                  <td>
                    {k.scopes.map((s) => (
                      <Badge key={s}>{s}</Badge>
                    ))}
                  </td>
                  <td>{k.expired ? <Badge kind="negative">expired</Badge> : k.valid_until ? fmtDate(k.valid_until) : <span className="faint">never</span>}</td>
                  <td className="row end">
                    {manage && (
                      <>
                        <button className="btn sm" onClick={() => setEditing(k)}>
                          Edit
                        </button>
                        <button className="btn sm" onClick={() => setRevealed(k)}>
                          Show
                        </button>
                        <button className="btn sm ghost" title="Reset the secret" onClick={() => reset(k)}>
                          <Icon name="refresh" />
                        </button>
                        <button className="btn sm ghost" title="Delete" onClick={() => remove(k)}>
                          <Icon name="trash" />
                        </button>
                      </>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {editing && (
        <KeyModal
          apikey={editing === 'new' ? null : editing}
          servers={keyed}
          onClose={(saved, created) => {
            setEditing(null);
            if (saved) {
              keys.reload();
              if (created) setRevealed(saved);
            }
          }}
        />
      )}
      {revealed && <SecretOnce apikey={revealed} onClose={() => setRevealed(null)} />}
    </div>
  );
}
