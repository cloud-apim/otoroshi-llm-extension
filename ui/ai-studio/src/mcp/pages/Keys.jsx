import { useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, CopyButton, Empty, ErrorAlert, Field, LinesInput, Loading, Modal, NumberInput, PageHeader, Pager, Segmented, Select, TextInput, Toggle, useAsync, useConfirm, useToast, usePaged } from '../../components/ui';
import { DAY, EXPIRIES, Expiry, expiryOf, localDay, OWNER_KINDS, ownerKindOf } from '../../components/apikeyparts';
import { Icon } from '../../components/icons';
import { isExpired, OWNER_PATTERN, ownerOf, usesWorkspaceQuotas, validUntilOf } from '../../lib/apikeys';
import { backend } from '../../lib/backend';
import { bootstrap } from '../../lib/bootstrap';
import { fmtDate, fmtInt } from '../../lib/format';
import { Link } from '../../lib/router';

// The api keys of the clients of the servers protected by api keys: the screen of AI Studio, with servers and
// scopes where AI Studio has models and credit limits.

const SERVER_MODES = [
  { value: 'all', label: 'All servers' },
  { value: 'selected', label: 'Selected servers' },
];

// the servers a key reaches, as a short label for the list
function ServersBadge({ apikey }) {
  if (apikey.all_servers) {
    return (
      <Badge kind="info" title="Every server protected by API keys, the next ones too">
        all servers
      </Badge>
    );
  }
  const n = apikey.servers.length;
  return n === 0 ? <Badge kind="warning">no server</Badge> : <Badge kind="info">{`${n} server${n === 1 ? '' : 's'}`}</Badge>;
}

function KeyModal({ workspace, apikey, servers, onClose, onSaved }) {
  const toast = useToast();
  const c = bootstrap.config || {};
  const [form, setForm] = useState(() => ({
    ownerKind: ownerKindOf(apikey),
    teammate: ownerKindOf(apikey) === 'teammate' ? ownerOf(apikey) : '',
    name: apikey ? apikey.name : '',
    description: apikey ? apikey.description : '',
    enabled: apikey ? apikey.enabled : true,
    expiry: validUntilOf(apikey) !== null ? 'date' : 'never',
    expiryDate: validUntilOf(apikey) !== null ? localDay(validUntilOf(apikey)) : '',
    serverMode: !apikey || apikey.all_servers ? 'all' : 'selected',
    selected: apikey ? apikey.servers : [],
    scopes: apikey ? apikey.scopes : [],
    override: apikey ? !usesWorkspaceQuotas(apikey) : false,
    throttlingQuota: apikey ? apikey.quotas.throttling_quota : c.default_throttling_quota,
    dailyQuota: apikey ? apikey.quotas.daily_quota : c.default_daily_quota,
    monthlyQuota: apikey ? apikey.quotas.monthly_quota : c.default_monthly_quota,
  }));
  const [saving, setSaving] = useState(false);
  const set = (patch) => setForm((f) => ({ ...f, ...patch }));
  const owner = form.ownerKind === 'me' ? bootstrap.user.email : form.ownerKind === 'teammate' ? form.teammate.trim() : null;
  const invalidOwner = form.ownerKind !== 'workspace' && !OWNER_PATTERN.test(owner || '');
  const validUntil = expiryOf(form, apikey);
  const wasExpired = !!apikey && isExpired(apikey);
  // an expired key can be saved as is, but a new date must be in the future
  const staysExpired = wasExpired && validUntil === validUntilOf(apikey);
  const pastDate = validUntil !== null && validUntil !== undefined && validUntil <= Date.now() && !staysExpired;
  const invalidExpiry = validUntil === undefined || pastDate;
  const invalidServers = form.serverMode === 'selected' && form.selected.length === 0;
  // the servers asking for a key, and the ones the key already reaches
  const pickable = servers.filter((s) => s.auth.mode === 'apikey' || form.selected.includes(s.id));
  // an expired key reads as disabled: giving it a new date enables it again
  const setExpiry = (patch) =>
    setForm((f) => {
      const next = { ...f, ...patch };
      const v = expiryOf(next, apikey);
      return wasExpired && (v === null || (v !== undefined && v > Date.now())) ? { ...next, enabled: true } : next;
    });

  const save = async () => {
    setSaving(true);
    try {
      const body = {
        name: form.name,
        description: form.description || '',
        enabled: form.enabled !== false,
        owner,
        valid_until: validUntil,
        all_servers: form.serverMode === 'all',
        ...(form.serverMode === 'selected' ? { servers: form.selected } : {}),
        scopes: form.scopes,
        quotas: form.override ? { throttling_quota: Number(form.throttlingQuota), daily_quota: Number(form.dailyQuota), monthly_quota: Number(form.monthlyQuota) } : null,
      };
      const saved = apikey
        ? await backend.run('keys.update', workspace.id, { kid: apikey.client_id, body })
        : await backend.run('keys.create', workspace.id, { body });
      toast.success(apikey ? 'API key saved' : 'API key created');
      onSaved(apikey ? null : saved);
    } catch (e) {
      toast.error(e);
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      open
      onClose={onClose}
      title={apikey ? `Edit ${apikey.name}` : 'Create API Key'}
      footer={
        <>
          <button className="btn" onClick={onClose}>
            Cancel
          </button>
          <button className="btn primary" disabled={!form.name.trim() || invalidOwner || invalidExpiry || invalidServers || saving} onClick={save}>
            {saving ? 'Saving…' : apikey ? 'Save' : 'Create'}
          </button>
        </>
      }
    >
      <Field label="Owner" hint="The calls of the key count for its owner in the activity and the audit trail. Workspace keys have no individual owner: use them for shared assistants and apps.">
        <div className="stack tight">
          <div>
            <Segmented value={form.ownerKind} onChange={(v) => set({ ownerKind: v })} options={OWNER_KINDS} />
          </div>
          {form.ownerKind === 'me' && <TextInput value={bootstrap.user.email} onChange={() => {}} disabled />}
          {form.ownerKind === 'teammate' && <TextInput value={form.teammate} onChange={(v) => set({ teammate: v })} placeholder="jane@company.com" type="email" />}
        </div>
      </Field>
      <Field label="Name">
        <TextInput value={form.name} onChange={(v) => set({ name: v })} placeholder="Claude for the support team" autoFocus />
      </Field>
      <Field label="Description">
        <TextInput value={form.description} onChange={(v) => set({ description: v })} placeholder="What uses it" />
      </Field>
      <div className="form-grid">
        <Field
          label="Expires"
          hint={
            staysExpired
              ? `Expired on ${fmtDate(validUntil)}: the gateway refuses this key until it gets a new date.`
              : form.expiry === 'never'
                ? 'The key works until you disable or delete it.'
                : form.expiry === 'date'
                  ? 'The key works through the end of that day, then the gateway refuses it.'
                  : `On ${fmtDate(validUntil)}, then the gateway refuses it.`
          }
        >
          <Select value={form.expiry} onChange={(v) => setExpiry({ expiry: v, expiryDate: v === 'date' && !form.expiryDate ? localDay(Date.now() + 30 * DAY) : form.expiryDate })} options={EXPIRIES} />
        </Field>
        {form.expiry === 'date' && (
          <Field label="Valid until" error={pastDate ? 'Pick a date in the future.' : validUntil === undefined ? 'Pick a date.' : null}>
            <TextInput type="date" value={form.expiryDate} min={localDay(Date.now())} onChange={(v) => setExpiry({ expiryDate: v })} />
          </Field>
        )}
      </div>
      <Field
        label="Servers"
        hint={
          form.serverMode === 'all'
            ? 'The key can call every server of the workspace protected by API keys, the ones made later too.'
            : 'The key can only call these servers.'
        }
        error={invalidServers ? 'Select at least one server.' : null}
      >
        <div className="stack tight">
          <div>
            <Segmented value={form.serverMode} onChange={(v) => set({ serverMode: v })} options={SERVER_MODES} />
          </div>
          {form.serverMode === 'selected' &&
            (pickable.length === 0 ? (
              <div className="muted small">No server protected by API keys yet.</div>
            ) : (
              <div className="model-checklist-items">
                {pickable.map((s) => (
                  <label key={s.id} className="check" title={s.url}>
                    <input type="checkbox" checked={form.selected.includes(s.id)} onChange={(e) => set({ selected: e.target.checked ? [...form.selected, s.id] : form.selected.filter((x) => x !== s.id) })} />
                    <span className="truncate">{s.name}</span>
                    {s.auth.mode !== 'apikey' && (
                      <Badge kind="warning" title="This server does not ask for an API key: its callers are not checked against the key">
                        {s.auth.mode === 'oauth' ? 'OAuth2' : 'public'}
                      </Badge>
                    )}
                  </label>
                ))}
              </div>
            ))}
        </div>
      </Field>
      <Field label="Scopes" hint="One per line: the tools a server reserves to some scopes are offered to the keys that carry them.">
        <LinesInput value={form.scopes} onChange={(v) => set({ scopes: v })} rows={2} placeholder="bookings" />
      </Field>
      <Field label="Quotas">
        <label className="check">
          <input type="checkbox" checked={form.override} onChange={(e) => set({ override: e.target.checked })} />
          Override the default quotas for this key
        </label>
      </Field>
      <div className="form-grid">
        <Field label="Requests per second" hint={`default: ${fmtInt(c.default_throttling_quota)}`}>
          <NumberInput value={form.throttlingQuota} disabled={!form.override} onChange={(v) => set({ throttlingQuota: v })} />
        </Field>
        <Field label="Requests per day" hint={`default: ${fmtInt(c.default_daily_quota)}`}>
          <NumberInput value={form.dailyQuota} disabled={!form.override} onChange={(v) => set({ dailyQuota: v })} />
        </Field>
        <Field label="Requests per month" hint={`default: ${fmtInt(c.default_monthly_quota)}`}>
          <NumberInput value={form.monthlyQuota} disabled={!form.override} onChange={(v) => set({ monthlyQuota: v })} />
        </Field>
        <Field label="Enabled" hint={staysExpired ? 'Expired keys stay disabled.' : null}>
          <Toggle value={form.enabled && !staysExpired} disabled={staysExpired} onChange={(v) => set({ enabled: v })} />
        </Field>
      </div>
    </Modal>
  );
}

function RevealModal({ workspace, apikey, created, onClose, onReset }) {
  const toast = useToast();
  const confirm = useConfirm();
  const [full, setFull] = useState(!!created);
  const [fresh, setFresh] = useState(created || null);
  const [resetting, setResetting] = useState(false);
  // the read of a key giving its secret
  const key = useAsync(() => (created ? Promise.resolve(created) : backend.run('keys.reveal', workspace.id, { kid: apikey.client_id })), [apikey.client_id]);
  const current = fresh || key.data || apikey;
  const bearer = current.bearer;
  const validUntil = validUntilOf(current);

  const reset = () => {
    confirm({
      title: `Reset the secret of ${apikey.name}?`,
      message: 'The key gets a new secret. The clients still using the current one are refused within a few seconds.',
      danger: true,
      confirmLabel: 'Reset secret',
    }).then(async (ok) => {
      if (!ok) return;
      setResetting(true);
      try {
        setFresh(await backend.run('keys.resetSecret', workspace.id, { kid: apikey.client_id }));
        setFull(true);
        toast.success('Secret reset: copy the new key');
        if (onReset) onReset();
      } catch (e) {
        toast.error(e);
      } finally {
        setResetting(false);
      }
    });
  };

  return (
    <Modal
      open
      onClose={onClose}
      title={`API key ${apikey.name}`}
      footer={
        <>
          <button className="btn danger left" disabled={resetting || key.loading} onClick={reset} title="Replace the secret of this key">
            <Icon name="refresh" />
            {resetting ? 'Resetting…' : 'Reset secret'}
          </button>
          <button className="btn primary" onClick={onClose}>
            Done
          </button>
        </>
      }
    >
      <p className="muted">
        {created ? 'Your new key: copy it now. ' : fresh ? 'This is the new key: update your clients with it. ' : ''}Clients send it as a bearer token (
        <span className="mono">Authorization: Bearer …</span>). Keep it secret.
      </p>
      {isExpired(current) ? (
        <p className="warning-text">This key expired on {fmtDate(validUntil)}: edit it to give it a new date.</p>
      ) : (
        validUntil !== null && <p className="muted small">Valid until {fmtDate(validUntil)}.</p>
      )}
      {key.loading && <Loading />}
      {bearer && (
        <>
          <div className="secret">{full ? bearer : bearer.substring(0, 24) + '••••••••••••••••••••••••'}</div>
          <div className="row">
            <CopyButton text={bearer} className="btn sm" label="Copy" />
            <button className="btn sm ghost" onClick={() => setFull(!full)}>
              <Icon name={full ? 'eyeOff' : 'eye'} />
              {full ? 'Hide' : 'Reveal'}
            </button>
          </div>
          {current.client_secret && (
            <details className="small">
              <summary className="muted">Or as two headers, for the clients that can not send a bearer token</summary>
              <div className="stack tight" style={{ marginTop: 8 }}>
                <div className="row between">
                  <span className="mono">Otoroshi-Client-Id: {current.client_id}</span>
                  <CopyButton text={current.client_id} />
                </div>
                <div className="row between">
                  <span className="mono">Otoroshi-Client-Secret: {full ? current.client_secret : '••••••••••••••••'}</span>
                  <CopyButton text={current.client_secret} />
                </div>
              </div>
            </details>
          )}
        </>
      )}
    </Modal>
  );
}

export function KeysPage() {
  const { workspace } = useWorkspace();
  const can = useCan();
  const manage = can('keys:manage');
  const toast = useToast();
  const confirm = useConfirm();
  const [editing, setEditing] = useState(null);
  const [revealing, setRevealing] = useState(null);
  const data = useAsync(async () => {
    const [keys, servers] = await Promise.all([backend.run('keys.list', workspace.id), backend.run('servers.list', workspace.id)]);
    return { keys, servers };
  }, [workspace.id]);
  const keys = (data.data && data.data.keys) || [];
  const servers = (data.data && data.data.servers) || [];
  const nameOf = (sid) => (servers.find((s) => s.id === sid) || {}).name || sid;
  const [search, setSearch] = useState('');
  const needle = search.trim().toLowerCase();
  const found = needle ? keys.filter((k) => [k.name, ownerOf(k), k.client_id].some((v) => (v || '').toLowerCase().includes(needle))) : keys;
  const paged = usePaged(found, 20, needle);

  const toggle = (apikey) => {
    backend
      .run('keys.update', workspace.id, { kid: apikey.client_id, body: { enabled: !apikey.enabled } })
      .then(() => data.reload())
      .catch(toast.error);
  };

  const remove = (apikey) => {
    confirm({ title: `Delete ${apikey.name}?`, message: 'The clients using this key are refused from now on.', danger: true, confirmLabel: 'Delete' }).then(async (ok) => {
      if (!ok) return;
      try {
        await backend.run('keys.delete', workspace.id, { kid: apikey.client_id });
        toast.success('API key deleted');
        data.reload();
      } catch (e) {
        toast.error(e);
      }
    });
  };

  return (
    <div className="content">
      <PageHeader title="API Keys" description="The credentials of the clients of the servers protected by API keys.">
        {manage && (
          <button className="btn primary" onClick={() => setEditing({})}>
            New Key
          </button>
        )}
      </PageHeader>
      <ErrorAlert error={data.error} />
      {keys.length > 0 && (
        <div className="row" style={{ marginBottom: 12 }}>
          <input className="input search sm" style={{ maxWidth: 280 }} placeholder="Search name, owner, client id" value={search} onChange={(e) => setSearch(e.target.value)} />
        </div>
      )}
      <div className="card flush">
        <Pager paged={paged} position="top" />
        {data.loading && !data.data && (
          <div style={{ padding: 20 }}>
            <Loading />
          </div>
        )}
        {data.data && keys.length === 0 && (
          <Empty
            title="No API key yet"
            action={
              manage ? (
                <button className="btn primary" onClick={() => setEditing({})}>
                  Create a key
                </button>
              ) : null
            }
          >
            Create one per client — an assistant, an app, a teammate — so its calls are followed on their own.
          </Empty>
        )}
        {keys.length > 0 && found.length === 0 && <Empty>No key matches “{search.trim()}”.</Empty>}
        {found.length > 0 && (
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>Name</th>
                  <th>Owner</th>
                  <th>Client id</th>
                  <th>Scopes</th>
                  <th>Quotas</th>
                  <th>Expires</th>
                  <th>Status</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {paged.shown.map((k) => (
                  <tr key={k.client_id}>
                    <td>
                      <span className="row nowrap" style={{ gap: 8 }} title={k.all_servers ? 'Every server protected by API keys' : k.servers.map(nameOf).join(', ')}>
                        {k.name}
                        <ServersBadge apikey={k} />
                      </span>
                    </td>
                    <td className="truncate" style={{ maxWidth: 220 }}>
                      {ownerOf(k) || <span className="muted">Workspace key</span>}
                    </td>
                    <td className="mono truncate" style={{ maxWidth: 260 }}>
                      {k.client_id}
                    </td>
                    <td>
                      {k.scopes.length ? (
                        k.scopes.map((s) => <Badge key={s}>{s}</Badge>)
                      ) : (
                        <span className="muted">none</span>
                      )}
                    </td>
                    <td className="muted">{usesWorkspaceQuotas(k) ? 'default' : `${fmtInt(k.quotas.throttling_quota)}/s · ${fmtInt(k.quotas.daily_quota)}/d`}</td>
                    <td className="nowrap">
                      <Expiry apikey={k} />
                    </td>
                    <td>
                      {isExpired(k) ? (
                        <Toggle value={false} disabled onChange={() => {}} title="Expired: edit the key to give it a new date" />
                      ) : (
                        <Toggle value={k.enabled} disabled={!manage} onChange={() => toggle(k)} title={k.enabled ? 'Enabled' : 'Disabled'} />
                      )}
                    </td>
                    <td className="actions">
                      {can('activity:read') && (
                        <Link className="btn sm icon" to={`/workspaces/${workspace.id}/activity?apikey=${encodeURIComponent(k.client_id)}`} title="Activity of this key">
                          <Icon name="chart" />
                        </Link>
                      )}
                      {manage && (
                        <button className="btn sm icon" onClick={() => setRevealing({ apikey: k })} title="Show or reset the key">
                          <Icon name="key" />
                        </button>
                      )}
                      {manage && (
                        <button className="btn sm" onClick={() => setEditing({ apikey: k })}>
                          Edit
                        </button>
                      )}
                      {manage && (
                        <button className="btn sm ghost" onClick={() => remove(k)}>
                          Delete
                        </button>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        <Pager paged={paged} position="bottom" />
      </div>
      {editing && (
        <KeyModal
          workspace={workspace}
          apikey={editing.apikey}
          servers={servers}
          onClose={() => setEditing(null)}
          onSaved={(created) => {
            setEditing(null);
            data.reload();
            if (created) setRevealing({ apikey: created, created });
          }}
        />
      )}
      {revealing && <RevealModal workspace={workspace} apikey={revealing.apikey} created={revealing.created} onClose={() => setRevealing(null)} onReset={() => data.reload()} />}
      {keys.length > 0 && (
        <p className="faint small mt">
          <Badge kind="info">Tip</Badge> New keys and changes are picked up by the gateway within a few seconds.
        </p>
      )}
    </div>
  );
}
