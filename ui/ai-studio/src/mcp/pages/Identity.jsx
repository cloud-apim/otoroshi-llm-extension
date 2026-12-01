import { useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Card, Empty, ErrorAlert, Field, LinesInput, Loading, Modal, PageHeader, SecretInput, TextInput, useAsync, useConfirm, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';

function Discovery({ doc }) {
  if (!doc) return null;
  const check = (ok, label, help) => (
    <div className="row" title={help}>
      {ok ? <Badge kind="positive">yes</Badge> : <Badge kind="warning">no</Badge>}
      <span>{label}</span>
    </div>
  );
  return (
    <div className="card stack tight">
      <strong className="mono small">{doc.issuer}</strong>
      {check(!!doc.jwks_uri, 'Signed tokens (JWKS)', 'The tokens of the users are checked with its public keys, without calling it on every request.')}
      {check(!!doc.introspection_endpoint, 'Token introspection', 'Opaque tokens can be checked with it.')}
      {check(doc.dynamic_registration, 'Dynamic client registration', 'MCP clients like Claude register themselves: nothing to create for them.')}
      {check(doc.pkce, 'PKCE (S256)', 'Required by the MCP authorization flow.')}
      {check(doc.client_id_metadata_documents, 'Client ID metadata documents', 'ChatGPT and Claude sign in with the url of a document describing them: nothing to register.')}
      {check(doc.iss_parameter, 'Issuer in the authorization response (RFC 9207)', 'ChatGPT then uses its stable redirect uri.')}
      <span className="faint small mono">{doc.discovery_url}</span>
    </div>
  );
}

function ProviderModal({ provider, onClose }) {
  const { workspace } = useWorkspace();
  const toast = useToast();
  const [name, setName] = useState(provider ? provider.name : '');
  const [issuer, setIssuer] = useState(provider ? provider.issuer : '');
  const [clientId, setClientId] = useState(provider ? provider.client_id : '');
  const [clientSecret, setClientSecret] = useState(provider ? provider.client_secret : '');
  const [scopes, setScopes] = useState(provider ? provider.scopes : ['openid', 'profile', 'email']);
  const [doc, setDoc] = useState(null);
  const [error, setError] = useState(null);
  const [saving, setSaving] = useState(false);
  const discover = () => {
    setError(null);
    backend.run('identity.discover', workspace.id, { body: { issuer } }).then(setDoc).catch((e) => { setDoc(null); setError(e); });
  };
  const save = () => {
    setSaving(true);
    const body = { name, issuer, client_id: clientId, client_secret: clientSecret, scopes };
    const op = provider ? backend.run('identity.update', workspace.id, { pid: provider.id, body }) : backend.run('identity.create', workspace.id, { body });
    op.then(() => {
      toast.success('Identity provider saved');
      onClose(true);
    })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };
  return (
    <Modal
      open
      onClose={() => onClose(false)}
      title={provider ? provider.name : 'New identity provider'}
      size="wide"
      footer={
        <>
          <button className="btn" onClick={() => onClose(false)}>
            Cancel
          </button>
          <button className="btn primary" disabled={!name.trim() || !issuer.trim() || saving} onClick={save}>
            {saving ? 'Saving…' : 'Save'}
          </button>
        </>
      }
    >
      <Field label="Name">
        <TextInput value={name} onChange={setName} placeholder="Company Keycloak" autoFocus />
      </Field>
      <Field label="Issuer or configuration URL" hint="The issuer (a Keycloak realm: https://keycloak.example.com/realms/<realm>), or the URL of its configuration as it gives it: …/.well-known/openid-configuration, or …/.well-known/oauth-authorization-server.">
        <div className="row">
          <TextInput className="grow mono" value={issuer} onChange={setIssuer} placeholder="https://keycloak.example.com/realms/company/.well-known/openid-configuration" />
          <button className="btn" disabled={!issuer.trim()} onClick={discover}>
            Check
          </button>
        </div>
      </Field>
      <ErrorAlert error={error} />
      <Discovery doc={doc} />
      <div className="grid cols-2">
        <Field label="Client id" hint="A confidential client of the gateway, for introspection of opaque tokens. Optional with signed tokens.">
          <TextInput className="mono" value={clientId} onChange={setClientId} placeholder="mcp-gateway" />
        </Field>
        <Field label="Client secret">
          <SecretInput value={clientSecret} onChange={setClientSecret} />
        </Field>
      </div>
      <Field label="Scopes" hint="The scopes the servers announce to their clients, one per line. Add the ones your tools require.">
        <LinesInput value={scopes} onChange={setScopes} rows={4} />
      </Field>
    </Modal>
  );
}

export function IdentityPage() {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const confirm = useConfirm();
  const [editing, setEditing] = useState(null);
  const providers = useAsync(() => backend.run('identity.list', workspace.id), [workspace.id]);
  const list = providers.data || [];
  const remove = (p) =>
    confirm({ title: `Delete ${p.name}?`, message: 'Its auth module is deleted from Otoroshi.', danger: true, confirmLabel: 'Delete' }).then(
      (ok) => ok && backend.run('identity.delete', workspace.id, { pid: p.id }).then(() => providers.reload()).catch(toast.error)
    );
  return (
    <div className="content">
      <PageHeader title="Identity" description="The OAuth2 / OIDC servers your users sign in with, for the servers protected the MCP way.">
        {can('config:write') && (
          <button className="btn primary" onClick={() => setEditing('new')}>
            <Icon name="plus" />
            New identity provider
          </button>
        )}
      </PageHeader>
      <ErrorAlert error={providers.error} />
      {providers.loading && !providers.data && <Loading />}
      {providers.data && list.length === 0 && (
        <div className="card">
          <Empty title="No identity provider yet">
            Bring your Keycloak, Auth0, Okta or Entra ID: assistants then sign their user in, and each tool knows who calls it.
          </Empty>
        </div>
      )}
      {list.length > 0 && (
        <div className="card">
          <table className="table">
            <thead>
              <tr>
                <th>Name</th>
                <th>Issuer</th>
                <th>Servers</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {list.map((p) => (
                <tr key={p.id}>
                  <td>
                    <strong>{p.name}</strong> {!p.owned && <Badge>shared</Badge>}
                  </td>
                  <td className="mono small truncate" style={{ maxWidth: 360 }}>
                    {p.issuer}
                  </td>
                  <td>{p.used_by.length}</td>
                  <td className="row end">
                    {can('config:write') && p.owned && (
                      <>
                        <button className="btn sm" onClick={() => setEditing(p)}>
                          Edit
                        </button>
                        <button className="btn sm ghost" onClick={() => remove(p)}>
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
      <Card title="With Keycloak" description="What the realm needs for MCP clients like Claude or ChatGPT to sign in.">
        <ol className="steps">
          <li>
            <strong>Client scopes.</strong> One client scope per scope your tools require (tickets:read, tickets:write…), added as optional scopes of the realm.
          </li>
          <li>
            <strong>Audience.</strong> An audience mapper putting the URL of the server (https://…/mcp) in the aud claim, so a token issued for one server is refused by the others.
          </li>
          <li>
            <strong>Clients.</strong> Allow anonymous dynamic client registration (Realm settings → Client registration), or create one client per MCP client with its redirect URIs.
          </li>
          <li>
            <strong>Here.</strong> Create the identity provider with the realm URL as issuer, then pick it in the Security tab of the server.
          </li>
        </ol>
      </Card>
      {editing && (
        <ProviderModal
          provider={editing === 'new' ? null : editing}
          onClose={(saved) => {
            setEditing(null);
            if (saved) providers.reload();
          }}
        />
      )}
    </div>
  );
}
