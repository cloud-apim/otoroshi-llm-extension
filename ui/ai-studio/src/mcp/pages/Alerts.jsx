import { useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Card, Empty, ErrorAlert, Field, Loading, Modal, NumberInput, PageHeader, Select, TextInput, Toggle, useAsync, useConfirm, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';
import { fmtDate } from '../../lib/format';

const FORMATS = [
  { value: 'slack', label: 'Slack' },
  { value: 'teams', label: 'Microsoft Teams' },
  { value: 'discord', label: 'Discord' },
  { value: 'generic', label: 'Webhook (json)' },
];

const SEVERITIES = [
  { value: 'info', label: 'Info' },
  { value: 'warning', label: 'Warning' },
  { value: 'critical', label: 'Critical' },
];

// what the threshold of a kind of alert means, and how it reads
const UNITS = {
  failure_rate: { label: 'Failure rate (%)', toForm: (v) => Math.round(v * 10000) / 100, fromForm: (v) => (Number(v) || 0) / 100 },
  latency_p95: { label: 'p95 latency (ms)' },
  failures: { label: 'Failed calls' },
  no_traffic: { label: 'Calls' },
  probe_failures: { label: 'Failed probes' },
  zero_trust_blocked: { label: 'Blocked calls' },
  security_enforced: { label: 'Blocked requests' },
};
const unitOf = (kind) => UNITS[kind] || { label: 'Threshold' };

function AlertModal({ alert, kinds, servers, onClose }) {
  const { workspace } = useWorkspace();
  const toast = useToast();
  const [kind, setKind] = useState(alert ? alert.kind : 'failure_rate');
  const u = unitOf(kind);
  const [name, setName] = useState(alert ? alert.name : '');
  const [threshold, setThreshold] = useState(alert ? (u.toForm ? u.toForm(alert.threshold) : alert.threshold) : kind === 'failure_rate' ? 5 : 0);
  const [windowMinutes, setWindowMinutes] = useState(alert ? alert.window_minutes : 5);
  const [cooldown, setCooldown] = useState(alert ? alert.cooldown_minutes : 15);
  const [severity, setSeverity] = useState(alert ? alert.severity : 'warning');
  const [server, setServer] = useState(alert ? alert.server || '' : '');
  const [enabled, setEnabled] = useState(alert ? alert.enabled : true);
  const [saving, setSaving] = useState(false);
  const k = kinds.find((x) => x.id === kind) || {};
  const save = () => {
    setSaving(true);
    const body = {
      kind,
      name: name || undefined,
      threshold: unitOf(kind).fromForm ? unitOf(kind).fromForm(threshold) : Number(threshold) || 0,
      window_minutes: windowMinutes,
      cooldown_minutes: cooldown,
      severity,
      server: server || null,
      enabled,
    };
    const op = alert ? backend.run('alerts.update', workspace.id, { aid: alert.id, body }) : backend.run('alerts.create', workspace.id, { body });
    op.then(() => {
      toast.success('Alert saved');
      onClose(true);
    })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };
  return (
    <Modal
      open
      onClose={() => onClose(false)}
      title={alert ? alert.name : 'New alert'}
      footer={
        <>
          <button className="btn" onClick={() => onClose(false)}>
            Cancel
          </button>
          <button className="btn primary" disabled={saving || (k.needs_server && !server)} onClick={save}>
            {saving ? 'Saving…' : 'Save'}
          </button>
        </>
      }
    >
      <Field label="When">
        <Select value={kind} onChange={setKind} options={kinds.map((x) => ({ value: x.id, label: x.label }))} />
      </Field>
      <div className="grid cols-2">
        <Field label={u.label}>
          <NumberInput value={threshold} onChange={setThreshold} />
        </Field>
        <Field label="Over the last (minutes)">
          <NumberInput value={windowMinutes} onChange={setWindowMinutes} />
        </Field>
        <Field label="Severity">
          <Select value={severity} onChange={setSeverity} options={SEVERITIES} />
        </Field>
        <Field label="Not again before (minutes)">
          <NumberInput value={cooldown} onChange={setCooldown} />
        </Field>
      </div>
      <Field label="Server" hint={k.needs_server ? 'This alert watches one server.' : 'Empty: every server of the workspace.'}>
        <Select value={server} onChange={setServer} options={[...(k.needs_server ? [] : [{ value: '', label: 'Every server' }]), ...servers.map((s) => ({ value: s.id, label: s.name }))]} placeholder={k.needs_server ? 'Pick a server' : undefined} />
      </Field>
      <Field label="Name" hint="Empty: what it watches.">
        <TextInput value={name} onChange={setName} placeholder={k.label} />
      </Field>
      <Field label="Enabled">
        <Toggle value={enabled} onChange={setEnabled} />
      </Field>
    </Modal>
  );
}

function ChannelsCard({ canWrite }) {
  const { workspace } = useWorkspace();
  const toast = useToast();
  const channels = useAsync(() => backend.run('channels.list', workspace.id), [workspace.id]);
  const [draft, setDraft] = useState(null);
  const save = (list) =>
    backend
      .run('channels.save', workspace.id, { body: { channels: list } })
      .then(() => {
        toast.success('Channels saved');
        setDraft(null);
        channels.reload();
      })
      .catch(toast.error);
  const list = channels.data || [];
  return (
    <Card
      title="Channels"
      description="Where the alerts are posted. A webhook url is a credential: it is never shown again once saved."
      actions={
        canWrite && (
          <button className="btn sm" onClick={() => setDraft({ name: '', format: 'slack', url: '', enabled: true })}>
            <Icon name="plus" />
            Add a channel
          </button>
        )
      }
    >
      <ErrorAlert error={channels.error} />
      {list.length === 0 && !draft && <div className="faint small">No channel: the alerts fire, and are only shown in the history below.</div>}
      {list.length > 0 && (
        <table className="table compact">
          <tbody>
            {list.map((c) => (
              <tr key={c.id}>
                <td>
                  <strong>{c.name}</strong>
                </td>
                <td>
                  <Badge>{(FORMATS.find((f) => f.value === c.format) || {}).label || c.format}</Badge>
                </td>
                <td className="mono small faint">{c.url_hint}</td>
                <td className="row end">
                  {canWrite && (
                    <>
                      <button
                        className="btn sm"
                        onClick={() =>
                          backend
                            .run('channels.test', workspace.id, { cid: c.id })
                            .then((r) => (r.ok ? toast.success('Test message posted') : toast.error(r.error)))
                            .catch(toast.error)
                        }
                      >
                        Test
                      </button>
                      <button className="btn sm ghost" onClick={() => save(list.filter((x) => x.id !== c.id))}>
                        <Icon name="trash" />
                      </button>
                    </>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {draft && (
        <div className="grid cols-3" style={{ marginTop: 12, alignItems: 'end' }}>
          <Field label="Name">
            <TextInput value={draft.name} onChange={(name) => setDraft({ ...draft, name })} placeholder="#ops-alerts" />
          </Field>
          <Field label="Kind">
            <Select value={draft.format} onChange={(format) => setDraft({ ...draft, format })} options={FORMATS} />
          </Field>
          <Field label="Webhook url" hint="Or a reference to a vault: ${vault://…}">
            <TextInput value={draft.url} onChange={(url) => setDraft({ ...draft, url })} placeholder="https://hooks.slack.com/services/…" />
          </Field>
          <div className="row">
            <button className="btn primary" disabled={!draft.url.trim()} onClick={() => save([...list, draft])}>
              Save the channel
            </button>
            <button className="btn" onClick={() => setDraft(null)}>
              Cancel
            </button>
          </div>
        </div>
      )}
    </Card>
  );
}

export function AlertsPage() {
  const { workspace, info } = useWorkspace();
  const threatStudio = !!(info && info.integrations && info.integrations.threat_studio);
  const can = useCan();
  const toast = useToast();
  const confirm = useConfirm();
  const [editing, setEditing] = useState(null);
  const alerts = useAsync(() => backend.run('alerts.list', workspace.id), [workspace.id]);
  const kinds = useAsync(() => backend.run('alerts.kinds', workspace.id), [workspace.id]);
  const servers = useAsync(() => backend.run('servers.list', workspace.id), [workspace.id]);
  const history = useAsync(() => backend.run('alerts.history', workspace.id), [workspace.id]);
  const write = can('config:write');
  const list = alerts.data || [];
  const remove = (a) =>
    confirm({ title: `Delete ${a.name}?`, danger: true, confirmLabel: 'Delete' }).then(
      (ok) => ok && backend.run('alerts.delete', workspace.id, { aid: a.id }).then(() => alerts.reload()).catch(toast.error)
    );
  return (
    <div className="content">
      <PageHeader title="Alerts" description="Be told when the servers fail, slow down, go quiet, or get attacked: checked every minute on the activity of the workspace.">
        {write && (
          <button className="btn primary" onClick={() => setEditing('new')}>
            <Icon name="plus" />
            New alert
          </button>
        )}
      </PageHeader>
      <ErrorAlert error={alerts.error} />
      {alerts.loading && !alerts.data && <Loading />}
      {alerts.data && list.length === 0 && (
        <div className="card">
          <Empty title="No alert yet">A failure rate over 5%, a p95 over a second, a source that stops answering: pick what matters, and where to be told.</Empty>
        </div>
      )}
      {list.length > 0 && (
        <div className="card">
          <table className="table">
            <thead>
              <tr>
                <th>Alert</th>
                <th>State</th>
                <th>Threshold</th>
                <th>Window</th>
                <th>Server</th>
                <th>Severity</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {list.map((a) => {
                const u = unitOf(a.kind);
                // its last firing, and whether it is still on (within its cooldown)
                const last = (history.data || []).find((h) => h.alertId === a.id || h.alertName === a.name);
                const lastAt = last ? new Date(last['@timestamp']).getTime() : null;
                const firing = lastAt && Date.now() - lastAt < Math.max(a.cooldown_minutes || 0, a.window_minutes || 0, 5) * 60 * 1000;
                return (
                  <tr key={a.id}>
                    <td>
                      <strong>{a.name}</strong> {!a.enabled && <Badge>disabled</Badge>}
                    </td>
                    <td>
                      {!a.enabled ? (
                        <span className="faint small">—</span>
                      ) : firing ? (
                        <Badge kind="negative" dot>
                          alerting
                        </Badge>
                      ) : (
                        <Badge kind="positive" dot>
                          ok
                        </Badge>
                      )}
                      {lastAt && <div className="faint small">last {fmtDate(lastAt)}</div>}
                    </td>
                    <td>
                      {u.toForm ? u.toForm(a.threshold) : a.threshold} <span className="faint small">{u.label}</span>
                    </td>
                    <td>{a.window_minutes} min</td>
                    <td>{a.server ? ((servers.data || []).find((s) => s.id === a.server) || {}).name || a.server : <span className="faint">every server</span>}</td>
                    <td>
                      <Badge kind={a.severity === 'critical' ? 'negative' : a.severity === 'warning' ? 'warning' : ''}>{a.severity}</Badge>
                    </td>
                    <td className="row end">
                      {write && (
                        <>
                          <button className="btn sm" onClick={() => setEditing(a)}>
                            Edit
                          </button>
                          <button className="btn sm ghost" onClick={() => remove(a)}>
                            <Icon name="trash" />
                          </button>
                        </>
                      )}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
      <ChannelsCard canWrite={write} />
      <Card title="History" description="The alerts that fired, newest first.">
        {(history.data || []).length === 0 ? (
          <div className="faint small">No alert fired yet.</div>
        ) : (
          <table className="table compact">
            <tbody>
              {(history.data || []).map((h, idx) => (
                <tr key={h['@id'] || idx}>
                  <td className="small">{fmtDate(h['@timestamp'])}</td>
                  <td>
                    <strong>{h.alertName}</strong>
                  </td>
                  <td>
                    <Badge kind={h.severity === 'critical' ? 'negative' : 'warning'}>{h.severity}</Badge>
                  </td>
                  <td className="small muted">{(h.conditions || []).map((c) => `${c.query}: ${c.value ?? 'n/a'}`).join(' · ')}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </Card>
      {editing && (
        <AlertModal
          alert={editing === 'new' ? null : editing}
          kinds={(kinds.data || []).filter((k) => k.id !== 'security_enforced' || threatStudio)}
          servers={servers.data || []}
          onClose={(saved) => {
            setEditing(null);
            if (saved) alerts.reload();
          }}
        />
      )}
    </div>
  );
}
