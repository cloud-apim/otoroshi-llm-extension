import { useEffect, useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Card, CopyButton, ErrorAlert, Field, Loading, Segmented, TextInput, Toggle, useAsync, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';
import { useQueryState } from '../../lib/router';
import { SubmissionSheet, usePublication, VersionsPanel } from './release';

const STATUS = {
  ok: { kind: 'positive', label: 'ok' },
  warn: { kind: 'warning', label: 'to check' },
  fail: { kind: 'negative', label: 'blocking' },
};

function Value({ label, value }) {
  if (value === null || value === undefined || value === '' || (Array.isArray(value) && value.length === 0)) return null;
  const text = Array.isArray(value) ? value.join('\n') : String(value);
  return (
    <>
      <dt>{label}</dt>
      <dd className="row" style={{ gap: 6 }}>
        <span className="mono small" style={{ whiteSpace: 'pre-wrap' }}>
          {text}
        </span>
        <CopyButton text={text} />
      </dd>
    </>
  );
}

const PARTS = [
  { value: 'checks', label: 'Checks' },
  { value: 'sheet', label: 'Submission sheet' },
  { value: 'versions', label: 'Versions' },
];

/**
 * Getting a server into the ChatGPT app directory, and keeping it there: what OpenAI checks, the submission sheet,
 * and the versions of the server behind the address of the app.
 */
export function PublishTab({ server, onSaved }) {
  const { workspace } = useWorkspace();
  const [query, setQuery] = useQueryState();
  const part = query.part || 'checks';
  const loaded = usePublication(workspace, server);
  const [publication, setPublication] = useState(null);
  useEffect(() => setPublication(loaded.data), [loaded.data]);
  const p = publication;
  return (
    <div className="stack">
      <div className="row between">
        <Segmented options={PARTS} value={part} onChange={(v) => setQuery({ part: v === 'checks' ? null : v })} />
        {p && (
          <div className="row" style={{ gap: 6 }}>
            {p.role === 'candidate' && <Badge kind="info">{`Next version, v${p.candidate.version}`}</Badge>}
            {p.role === 'live' && p.id && <Badge kind="positive">{`Live in the store, v${p.live.version || 1}`}</Badge>}
            {p.role === 'previous' && <Badge kind="warning">{`Previous version, v${p.previous.version}`}</Badge>}
            {p.id && <Badge kind={p.valid ? 'positive' : 'warning'}>{p.valid ? 'Sheet complete' : 'Sheet to complete'}</Badge>}
          </div>
        )}
      </div>
      <ErrorAlert error={loaded.error} />
      {part === 'checks' && <ReadinessPart server={server} onSaved={onSaved} />}
      {part !== 'checks' && !p && loaded.loading && <Loading />}
      {part === 'sheet' && p && <SubmissionSheet server={server} publication={p} onChange={setPublication} />}
      {part === 'versions' && p && <VersionsPanel server={server} publication={p} onChange={setPublication} onServerChanged={onSaved} />}
    </div>
  );
}

function ReadinessPart({ server, onSaved }) {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const write = can('config:write');
  const readiness = useAsync(() => backend.run('servers.readiness', workspace.id, { sid: server.id }), [workspace.id, server.id, server]);
  const [challenge, setChallenge] = useState(server.openai_challenge || '');
  const [saving, setSaving] = useState(false);
  const save = (body) => {
    setSaving(true);
    backend
      .run('servers.update', workspace.id, { sid: server.id, body })
      .then((saved) => {
        toast.success('Saved');
        onSaved(saved);
      })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };
  const r = readiness.data;
  const counts = r ? r.checks.reduce((acc, c) => ({ ...acc, [c.status]: (acc[c.status] || 0) + 1 }), {}) : {};
  const s = r && r.submission;
  return (
    <div className="stack">
      <Card
        title="ChatGPT app directory"
        description="What OpenAI checks when the server is submitted, checked on the server as it is now."
        actions={
          <button className="btn sm" onClick={readiness.reload} disabled={readiness.loading}>
            <Icon name="refresh" />
            Check again
          </button>
        }
      >
        <ErrorAlert error={readiness.error} />
        {readiness.loading && !r && <Loading />}
        {r && (
          <div className="stack">
            <div className="row" style={{ gap: 8 }}>
              {r.ready ? <Badge kind="positive">Nothing blocking</Badge> : <Badge kind="negative">{counts.fail} blocking</Badge>}
              {counts.warn > 0 && <Badge kind="warning">{counts.warn} to check</Badge>}
              <span className="faint small">{counts.ok || 0} ok</span>
            </div>
            <table className="table compact readiness">
              <tbody>
                {r.checks.map((c) => (
                  <tr key={c.id}>
                    <td style={{ width: 110 }}>
                      <Badge kind={STATUS[c.status].kind}>{STATUS[c.status].label}</Badge>
                    </td>
                    <td>
                      <strong>{c.label}</strong>
                      <div className="muted small">{c.detail}</div>
                      {c.items && <div className="mono small faint">{c.items.join(', ')}</div>}
                      {c.fix && c.status !== 'ok' && <div className="small">{c.fix}</div>}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Card>
      <fieldset className="bare stack" disabled={!write}>
        <Card title="For ChatGPT" description="Set here, on this server.">
          <div className="grid cols-2">
            <Field label="ChatGPT compatibility" hint="Each tool says how it is authenticated (securitySchemes); every tool is listed, and a call missing a scope asks the user to link their account again.">
              <Toggle value={!!server.chatgpt_compat} onChange={(chatgpt_compat) => save({ chatgpt_compat })} disabled={saving} />
            </Field>
            <Field
              label="Domain verification token"
              hint={server.openai_challenge_url ? `The token the OpenAI dashboard gives, served as text at ${server.openai_challenge_url}.` : 'Served at the root of the host of the server: only for servers exposed on a subdomain of their own.'}
            >
              <div className="row" style={{ gap: 8 }}>
                <TextInput className="mono" value={challenge} onChange={setChallenge} placeholder="the token of the dashboard" disabled={!server.openai_challenge_url} />
                <button className="btn" disabled={saving || challenge === (server.openai_challenge || '')} onClick={() => save({ openai_challenge: challenge })}>
                  Save
                </button>
              </div>
            </Field>
          </div>
        </Card>
      </fieldset>
      {s && (
        <Card title="For the OpenAI dashboard" description="What its submission form asks about the server, as the server gives it.">
          <dl className="facts wide">
            <Value label="MCP server URL" value={s.mcp_url} />
            <Value label="Transport" value={s.transport} />
            <Value label="Authentication" value={s.auth_type} />
            <Value label="Client registration" value={s.client_mode} />
            <Value label="CIMD client id" value={s.cimd_client_id} />
            <Value label="Issuer" value={s.issuer} />
            <Value label="Scopes" value={s.scopes} />
            <Value label="Redirect URIs to allow" value={s.redirect_uris} />
            <Value label="Domain verification" value={s.challenge_url} />
          </dl>
          <div className="stack tight" style={{ marginTop: 14 }}>
            <span className="label-small">Also asked at submission</span>
            <ul className="muted small" style={{ margin: 0, paddingLeft: 18 }}>
              <li>A name and a subtitle of 30 characters at most, a description, a category, an icon.</li>
              <li>Website, support, privacy policy and terms of service URLs.</li>
              <li>5 prompts that should use the server, 3 that should not, with what is expected: fill them in the submission sheet, and try them in the test chat first.</li>
              <li>A video of the app in use, and a demo account with sample data, without MFA, for the reviewers.</li>
            </ul>
          </div>
        </Card>
      )}
    </div>
  );
}
