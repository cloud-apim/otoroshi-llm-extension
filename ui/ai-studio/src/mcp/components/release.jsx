import { useEffect, useMemo, useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Card, Checks, ErrorAlert, Field, Loading, Select, TextArea, TextInput, Toggle, useAsync, useConfirm, useToast } from '../../components/ui';
import { Icon } from '../../components/icons';
import { backend } from '../../lib/backend';
import { useRouter } from '../../lib/router';
import { fmtDate, fmtRelative } from '../../lib/format';

const CATEGORY_LABELS = {
  BUSINESS: 'Business',
  COLLABORATION: 'Collaboration',
  DESIGN: 'Design',
  DEVELOPER_TOOLS: 'Developer tools',
  EDUCATION: 'Education',
  ENTERTAINMENT: 'Entertainment',
  FINANCE: 'Finance',
  FOOD: 'Food',
  LIFESTYLE: 'Lifestyle',
  NEWS: 'News',
  PRODUCTIVITY: 'Productivity',
  SHOPPING: 'Shopping',
  TRAVEL: 'Travel',
};

const EFFECTS = [
  { hint: 'readOnlyHint', key: 'read_only', yes: 'Read only', no: 'Writes', why: (v) => (v === false ? 'Why it changes data, and what' : 'Why it only reads') },
  { hint: 'openWorldHint', key: 'open_world', yes: 'Open world', no: 'Closed world', why: (v) => (v ? 'What it reaches beyond your systems' : 'Why it stays within your systems') },
  { hint: 'destructiveHint', key: 'destructive', yes: 'Destructive', no: 'Not destructive', why: (v) => (v ? 'What it deletes or overwrites, and how the user agrees' : 'Why it never deletes or overwrites') },
];

const EMPTY_CASE = { description: '', user_prompt: '', tools_triggered: [], expected_output: '', expected_output_url: '' };

// a text and its limit: the count turns red past it
function Counter({ value, max }) {
  const n = (value || '').length;
  return <span className={`small ${n > max ? 'negative-text' : 'faint'}`}>{`${n}/${max}`}</span>;
}

function issuesByField(issues) {
  const out = {};
  (issues || []).forEach((i) => {
    out[i.field] = out[i.field] ? `${out[i.field]} ${i.message}` : i.message;
  });
  return out;
}

function TestCase({ value, onChange, onRemove, tools, positive, index, issues, onTry }) {
  const set = (patch) => onChange({ ...value, ...patch });
  const at = `${positive ? 'test_cases' : 'negative_test_cases'}[${index}]`;
  const err = (f) => issues[`${at}.${f}`];
  return (
    <div className="test-case stack tight">
      <div className="row between">
        <strong className="small">{positive ? `Prompt ${index + 1}` : `Prompt ${index + 1} that should not use the app`}</strong>
        <div className="row" style={{ gap: 4 }}>
          <button className="btn sm ghost" disabled={!value.user_prompt} onClick={() => onTry(value.user_prompt)} title="Open the test chat on this server with this prompt">
            <Icon name="play" />
            Try in the chat
          </button>
          <button className="btn sm ghost" onClick={onRemove} title="Remove this prompt">
            <Icon name="trash" />
          </button>
        </div>
      </div>
      <div className="grid cols-2">
        <Field label="Scenario" hint="What the reviewer tests." error={err('description')}>
          <TextInput value={value.description || ''} onChange={(description) => set({ description })} placeholder={positive ? 'Find the flights of today' : 'A question about the weather'} />
        </Field>
        <Field label="User prompt" error={err('user_prompt')}>
          <TextArea rows={2} value={value.user_prompt || ''} onChange={(user_prompt) => set({ user_prompt })} placeholder={positive ? 'What are my flights today?' : "What's the weather in Paris?"} />
        </Field>
      </div>
      {positive && (
        <Field label="Tools it should call" error={err('tools_triggered')}>
          <Checks options={tools.map((t) => ({ value: t.name, label: t.name }))} value={value.tools_triggered || []} onChange={(tools_triggered) => set({ tools_triggered })} />
        </Field>
      )}
      <div className="grid cols-2">
        <Field label={positive ? 'Expected result' : 'Expected answer'} hint={positive ? undefined : 'A refusal, a question back, or a safe answer: the app is not called.'} error={err('expected_output')}>
          <TextArea rows={2} value={value.expected_output || ''} onChange={(expected_output) => set({ expected_output })} />
        </Field>
        <Field label="Expected result url" hint="Optional: a screenshot or a page showing it." error={err('expected_output_url')}>
          <TextInput value={value.expected_output_url || ''} onChange={(expected_output_url) => set({ expected_output_url })} placeholder="https://…" />
        </Field>
      </div>
    </div>
  );
}

/**
 * What the submission form of the OpenAI dashboard asks for the server, filled once and kept with the publication,
 * checked against the limits of OpenAI, and downloaded in the import format of the dashboard.
 */
export function SubmissionSheet({ server, publication, onChange }) {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const { navigate } = useRouter();
  const write = can('config:write');
  const [sheet, setSheet] = useState(publication.sheet);
  const [dirty, setDirty] = useState(false);
  const [saving, setSaving] = useState(false);
  useEffect(() => {
    setSheet(publication.sheet);
    setDirty(false);
  }, [publication]);
  const issues = useMemo(() => issuesByField(publication.issues), [publication.issues]);
  const errors = (publication.issues || []).filter((i) => i.severity === 'error');
  const limits = publication.limits || {};
  const tools = publication.tools || [];

  const set = (section, patch) => {
    setSheet((s) => ({ ...s, [section]: { ...(s[section] || {}), ...patch } }));
    setDirty(true);
  };
  const setCases = (key, cases) => {
    setSheet((s) => ({ ...s, [key]: cases }));
    setDirty(true);
  };
  const setJustification = (tool, key, value) => {
    setSheet((s) => ({ ...s, justifications: { ...(s.justifications || {}), [tool]: { ...((s.justifications || {})[tool] || {}), [key]: value } } }));
    setDirty(true);
  };
  const fillSuggestions = () => {
    setSheet((s) => {
      const j = { ...(s.justifications || {}) };
      tools.forEach((t) => {
        Object.entries(t.suggestions || {}).forEach(([k, v]) => {
          if (!(j[t.name] || {})[k]) j[t.name] = { ...(j[t.name] || {}), [k]: v };
        });
      });
      return { ...s, justifications: j };
    });
    setDirty(true);
  };

  const save = () => {
    setSaving(true);
    return backend
      .run('publication.save', workspace.id, { sid: server.id, body: sheet })
      .then((view) => {
        toast.success('Submission sheet saved');
        onChange(view);
        return view;
      })
      .catch((e) => {
        toast.error(e);
        throw e;
      })
      .finally(() => setSaving(false));
  };
  const download = () =>
    (dirty ? save() : Promise.resolve())
      .then(() => backend.run('publication.export', workspace.id, { sid: server.id }))
      .then((json) => {
        const blob = new Blob([JSON.stringify(json, null, 2)], { type: 'application/json' });
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = `${server.slug || 'app'}-chatgpt-submission.json`;
        a.click();
        URL.revokeObjectURL(url);
      })
      .catch(() => {});
  // the sheet is saved first: what was typed is not lost on the way to the chat
  const tryIt = (prompt) =>
    (dirty ? save() : Promise.resolve())
      .then(() => navigate(`/workspaces/${workspace.id}/chat?server=${encodeURIComponent(server.id)}&prompt=${encodeURIComponent(prompt)}`))
      .catch(() => {});

  const app = sheet.app || {};
  const links = sheet.links || {};
  const review = sheet.review || {};
  const positive = sheet.test_cases || [];
  const negative = sheet.negative_test_cases || [];
  const anySuggestion = tools.some((t) => Object.entries(t.suggestions || {}).some(([k]) => !(((sheet.justifications || {})[t.name] || {})[k])));

  return (
    <fieldset className="bare stack" disabled={!write} autoComplete="off" data-form-type="other">
      <div className="submission-bar row between">
        <div className="row" style={{ gap: 8 }}>
          {errors.length === 0 ? <Badge kind="positive">Ready to submit</Badge> : <Badge kind="negative">{errors.length} to fill or fix</Badge>}
          {dirty && <span className="faint small">Unsaved changes: the checks are the ones of the saved sheet.</span>}
        </div>
        <div className="row" style={{ gap: 8 }}>
          <button className="btn" onClick={download} title="The import file of the OpenAI dashboard (chatgpt-app-submission.v1.json)">
            <Icon name="download" />
            Download the import file
          </button>
          <button className="btn primary" disabled={!dirty || saving} onClick={() => save().catch(() => {})}>
            {saving ? 'Saving…' : 'Save'}
          </button>
        </div>
      </div>

      <Card title="Listing" description="What the app directory shows of the app.">
        <div className="grid cols-2">
          <Field label={<span className="row between">Name <Counter value={app.display_name} max={limits.display_name} /></span>} error={issues['app.display_name']}>
            <TextInput value={app.display_name || ''} onChange={(display_name) => set('app', { display_name })} />
          </Field>
          <Field label={<span className="row between">Subtitle <Counter value={app.subtitle} max={limits.subtitle} /></span>} error={issues['app.subtitle']}>
            <TextInput value={app.subtitle || ''} onChange={(subtitle) => set('app', { subtitle })} placeholder="What it does, in a few words" />
          </Field>
        </div>
        <Field label={<span className="row between">Description <Counter value={app.description} max={limits.description} /></span>} error={issues['app.description']}>
          <TextArea rows={5} value={app.description || ''} onChange={(description) => set('app', { description })} />
        </Field>
        <div className="grid cols-2">
          <Field label="Category" error={issues['app.category']}>
            <Select value={app.category || ''} onChange={(category) => set('app', { category: category || null })} options={(publication.categories || []).map((c) => ({ value: c, label: CATEGORY_LABELS[c] || c }))} placeholder="Pick a category" />
          </Field>
          <Field label={<span className="row between">Developer <Counter value={app.developer_name} max={limits.developer_name} /></span>} hint="The verified name the app is published under." error={issues['app.developer_name']}>
            <TextInput value={app.developer_name || ''} onChange={(developer_name) => set('app', { developer_name })} />
          </Field>
        </div>
      </Card>

      <Card title="Links" description="Public https pages OpenAI asks for.">
        <div className="grid cols-2">
          {[
            ['website_url', 'Website'],
            ['support_url', 'Support'],
            ['privacy_policy_url', 'Privacy policy'],
            ['terms_of_service_url', 'Terms of service'],
          ].map(([k, label]) => (
            <Field key={k} label={label} error={issues[`links.${k}`]}>
              <TextInput value={links[k] || ''} onChange={(v) => set('links', { [k]: v })} placeholder="https://…" />
            </Field>
          ))}
        </div>
      </Card>

      <Card title="Review" description="What the reviewers of OpenAI get.">
        <div className="grid cols-2">
          <Field label="Video of the app in use" hint="Showing the prompts below, at a url the reviewers can open." error={issues['review.demo_recording_url']}>
            <TextInput value={review.demo_recording_url || ''} onChange={(demo_recording_url) => set('review', { demo_recording_url })} placeholder="https://…" />
          </Field>
          <Field label="Demo account" hint="Its user name only: the password goes in the OpenAI dashboard, never here. Sample data, no MFA, no email or SMS code.">
            <TextInput
              value={review.reviewer_account || ''}
              onChange={(reviewer_account) => set('review', { reviewer_account })}
              placeholder="the user name of the account"
              autoComplete="off"
              data-1p-ignore="true"
              data-lpignore="true"
              data-bwignore="true"
              data-form-type="other"
            />
          </Field>
        </div>
        <div className="grid cols-2">
          <Field label="Release notes">
            <TextArea rows={3} value={review.release_notes || ''} onChange={(release_notes) => set('review', { release_notes })} />
          </Field>
          <Field label="Instructions for the reviewers">
            <TextArea rows={3} value={review.reviewer_instructions || ''} onChange={(reviewer_instructions) => set('review', { reviewer_instructions })} />
          </Field>
        </div>
        {(issues['review.iframes'] || review.iframes) && (
          <Field label="Embedded pages" hint="An app of the server frames other sites: what each page does, why, and who controls its domain." error={issues['review.iframes']}>
            <TextArea rows={3} value={review.iframes || ''} onChange={(iframes) => set('review', { iframes })} />
          </Field>
        )}
      </Card>

      <Card
        title="Effects of the tools"
        description="OpenAI asks why each tool reads only or writes, reaches the open world or not, destroys or not."
        actions={
          anySuggestion ? (
            <button className="btn sm" onClick={fillSuggestions}>
              <Icon name="sparkles" />
              Fill from the effects
            </button>
          ) : null
        }
      >
        {tools.length === 0 && <div className="muted">The server serves no tool yet.</div>}
        <div className="stack">
          {tools.map((t) => (
            <div key={t.name} className="tool-justifications stack tight">
              <div className="row" style={{ gap: 6 }}>
                <strong className="mono">{t.name}</strong>
                {EFFECTS.map((e) => {
                  const v = (t.annotations || {})[e.hint];
                  return v === undefined ? (
                    <Badge key={e.hint} kind="negative">
                      {e.hint} not said
                    </Badge>
                  ) : (
                    <Badge key={e.hint} kind={e.hint === 'destructiveHint' && v ? 'warning' : ''}>
                      {v ? e.yes : e.no}
                    </Badge>
                  );
                })}
              </div>
              <div className="grid cols-3">
                {EFFECTS.map((e) => {
                  const v = (t.annotations || {})[e.hint];
                  const value = ((sheet.justifications || {})[t.name] || {})[e.key] || '';
                  return (
                    <Field key={e.key} label={e.why(v)} error={issues[`justifications.${t.name}.${e.key}`] && !value ? 'Required.' : undefined}>
                      <TextArea rows={2} value={value} onChange={(x) => setJustification(t.name, e.key, x)} placeholder={(t.suggestions || {})[e.key] || ''} />
                    </Field>
                  );
                })}
              </div>
            </div>
          ))}
        </div>
      </Card>

      {[
        { key: 'test_cases', title: 'Prompts that should use the app', min: limits.test_cases || 5, list: positive, positive: true, description: 'The reviewers run them with the demo account: run each in the test chat first, and say what it should give.' },
        { key: 'negative_test_cases', title: 'Prompts that should not use the app', min: limits.negative_test_cases || 3, list: negative, positive: false, description: 'Requests the app must leave alone: what the assistant should answer instead.' },
      ].map((section) => (
        <Card
          key={section.key}
          title={
            <span className="row" style={{ gap: 8 }}>
              {section.title}
              <Badge kind={section.list.length >= section.min ? 'positive' : 'warning'}>{`${section.list.length}/${section.min}`}</Badge>
            </span>
          }
          description={section.description}
          actions={
            <button className="btn sm" onClick={() => setCases(section.key, [...section.list, { ...EMPTY_CASE }])}>
              <Icon name="plus" />
              Add a prompt
            </button>
          }
        >
          {issues[section.key] && <div className="alert warning small">{issues[section.key]}</div>}
          <div className="stack">
            {section.list.map((c, i) => (
              <TestCase
                key={i}
                index={i}
                value={c}
                positive={section.positive}
                tools={tools}
                issues={issues}
                onTry={tryIt}
                onChange={(next) => setCases(section.key, section.list.map((x, j) => (j === i ? next : x)))}
                onRemove={() => setCases(section.key, section.list.filter((_, j) => j !== i))}
              />
            ))}
          </div>
        </Card>
      ))}
    </fieldset>
  );
}

const GRACE = [
  { value: '0', label: 'Retire it right away' },
  { value: '24', label: 'Keep it 1 day' },
  { value: '72', label: 'Keep it 3 days' },
  { value: '168', label: 'Keep it 7 days' },
  { value: '720', label: 'Keep it 30 days' },
];

const HISTORY = {
  candidate: 'Next version prepared',
  switch: 'Switched',
  rollback: 'Rolled back',
  retire: 'Old version retired',
  discard: 'Next version discarded',
  schedule: 'Switch planned',
  unschedule: 'Planned switch canceled',
  switch_failed: 'Planned switch not run',
  removed: 'Server deleted',
};

// the plugins added to a route from the console, by the last part of their id
const pluginNames = (ids) => (ids || []).map((id) => id.split('.').pop()).join(', ');

function VersionCard({ label, version, server, current, extra, children }) {
  const { workspace } = useWorkspace();
  const { navigate } = useRouter();
  return (
    <div className={`version-card ${current ? 'current' : ''}`}>
      <div className="row between">
        <span className="label-small">{label}</span>
        {version ? <Badge>{`v${version}`}</Badge> : null}
      </div>
      {server ? (
        <>
          <button className="link-button" onClick={() => navigate(`/workspaces/${workspace.id}/servers/${server.id}?tab=publish&part=versions`)}>
            <strong>{server.name}</strong>
          </button>
          {current && <span className="faint small">this server</span>}
          {(server.urls || [server.url]).map((u) => (
            <span key={u} className="mono small truncate">
              {u}
            </span>
          ))}
          {extra}
        </>
      ) : (
        <span className="muted small">{extra}</span>
      )}
      {children}
    </div>
  );
}

/**
 * The versions of a published server: the live one the store reaches, the next one reviewed on an address of its
 * own, the one the last switch replaced; the switch, planned or not, the roll back, and what happened.
 */
export function VersionsPanel({ server, publication, onChange, onServerChanged }) {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const confirm = useConfirm();
  const { navigate } = useRouter();
  const write = can('config:write');
  const [busy, setBusy] = useState(false);
  const [copySources, setCopySources] = useState(false);
  const [grace, setGrace] = useState('72');
  const [at, setAt] = useState('');
  const [blocked, setBlocked] = useState(null);
  const p = publication;
  const diff = useAsync(() => (p.candidate ? backend.run('publication.diff', workspace.id, { sid: server.id }) : Promise.resolve(null)), [workspace.id, server.id, p.candidate && p.candidate.id, p.history && p.history.length]);

  const run = (op, body, message) => {
    setBusy(true);
    return backend
      .run(op, workspace.id, { sid: server.id, body })
      .then((view) => {
        if (message) toast.success(message);
        setBlocked(null);
        const gone = (op === 'publication.discard' && p.candidate && p.candidate.id === server.id) || (op === 'publication.retire' && p.previous && p.previous.id === server.id);
        // this server is gone: its live version is where the publication is now
        if (gone) return navigate(`/workspaces/${workspace.id}/servers/${view.live.id}?tab=publish&part=versions`);
        onChange(view);
        // a switch or a roll back moves the addresses of this server
        if ((op === 'publication.switch' || op === 'publication.rollback') && onServerChanged) {
          backend.run('servers.get', workspace.id, { sid: server.id }).then(onServerChanged).catch(() => {});
        }
      })
      .catch((e) => {
        if (e && e.status === 409 && e.body && e.body.checks) setBlocked(e.body.checks);
        else toast.error(e);
      })
      .finally(() => setBusy(false));
  };
  const switchNow = (force) =>
    confirm({
      title: `Switch to v${p.candidate.version}?`,
      message: `${p.candidate.name} takes the addresses of ${p.live.name}: the store reaches it right away. ${p.live.name} stays on a versioned address ${grace === '0' ? 'until it is retired, right away' : 'for the time chosen, to roll back'}.`,
      confirmLabel: 'Switch',
    }).then((ok) => ok && run('publication.switch', { grace_hours: Number(grace), force: !!force }, 'Switched'));
  const plan = () => run('publication.switch', { at: new Date(at).getTime(), grace_hours: Number(grace), force: false }, 'Switch planned');

  return (
    <fieldset className="bare stack" disabled={!write || busy}>
      <Card title="Versions" description="OpenAI never changes the url of a published app, and keeps the published version in the store while it reviews the next one. The next version is a copy of the live server on an address of its own; the switch gives it the addresses of the live one, without a gap.">
        <div className="versions">
          <VersionCard label="Previous" version={p.previous && p.previous.version} server={p.previous} current={p.previous && p.previous.id === server.id} extra={p.previous ? <span className="faint small">{p.previous.until ? `Retired ${fmtRelative(p.previous.until)} (${fmtDate(p.previous.until)})` : ''}</span> : 'None: a switch keeps the version it replaces here for a while.'}>
            {p.previous && (
              <div className="row" style={{ gap: 6 }}>
                <button
                  className="btn sm"
                  disabled={!!p.candidate}
                  title={p.candidate ? 'Discard the next version first: the version rolled back becomes the next one' : undefined}
                  onClick={() => confirm({ title: `Roll back to v${p.previous.version}?`, message: `${p.previous.name} takes the addresses back; ${p.live.name} becomes the next version again.`, confirmLabel: 'Roll back' }).then((ok) => ok && run('publication.rollback', {}, 'Rolled back'))}
                >
                  <Icon name="refresh" />
                  Roll back
                </button>
                <button className="btn sm ghost" onClick={() => confirm({ title: 'Retire the previous version now?', message: 'Its server and its route are deleted, with the copies made for it that nothing uses.', danger: true, confirmLabel: 'Retire' }).then((ok) => ok && run('publication.retire', {}, 'Retired'))}>
                  Retire now
                </button>
              </div>
            )}
          </VersionCard>
          <VersionCard label="Live, in the store" version={p.live && p.live.version} server={p.live} current={p.live && p.live.id === server.id} />
          <VersionCard
            label="Next, in review"
            version={p.candidate && p.candidate.version}
            server={p.candidate}
            current={p.candidate && p.candidate.id === server.id}
            extra={p.candidate ? null : 'None yet: prepare one to change the server while the live version serves the store.'}
          >
            {!p.candidate && p.live && (
              <div className="stack tight">
                <label className="check small">
                  <Toggle value={copySources} onChange={setCopySources} />
                  Copy the sources too (else shared with the live version)
                </label>
                <button className="btn sm primary" onClick={() => run('publication.candidate', { copy_sources: copySources }, 'Next version ready')}>
                  <Icon name="plus" />
                  Prepare the next version
                </button>
              </div>
            )}
          </VersionCard>
        </div>
      </Card>

      {p.candidate && (
        <Card title={`What changes in v${p.candidate.version}`} description="The tools of the next version against the live one. OpenAI holds the new tools of a published app until it approves them.">
          {diff.loading && !diff.data && <Loading />}
          <ErrorAlert error={diff.error} />
          {diff.data && (
            <div className="stack tight">
              {diff.data.added.length + diff.data.removed.length + diff.data.changed.length === 0 && <div className="muted">Same tools, unchanged.</div>}
              {diff.data.added.length > 0 && (
                <div>
                  <Badge kind="warning">New, held until approved</Badge> <span className="mono small">{diff.data.added.join(', ')}</span>
                </div>
              )}
              {diff.data.removed.length > 0 && (
                <div>
                  <Badge kind="negative">Removed</Badge> <span className="mono small">{diff.data.removed.join(', ')}</span>
                </div>
              )}
              {diff.data.changed.map((c) => (
                <div key={c.name}>
                  <Badge>Changed</Badge> <span className="mono small">{c.name}</span> <span className="faint small">{c.fields.join(', ')}</span>
                </div>
              ))}
              {diff.data.plugins && diff.data.plugins.missing.length > 0 && (
                <div>
                  <Badge kind="negative">Plugins it does not have</Badge> <span className="mono small">{pluginNames(diff.data.plugins.missing)}</span>
                </div>
              )}
              {diff.data.plugins && diff.data.plugins.changed.length > 0 && (
                <div>
                  <Badge kind="negative">Plugins with other settings</Badge> <span className="mono small">{pluginNames(diff.data.plugins.changed)}</span>
                </div>
              )}
              {diff.data.plugins && diff.data.plugins.added.length > 0 && (
                <div>
                  <Badge>New plugins</Badge> <span className="mono small">{pluginNames(diff.data.plugins.added)}</span>
                </div>
              )}
            </div>
          )}
        </Card>
      )}

      {p.candidate && (
        <Card title="Switch" description={`The store reaches ${p.candidate.name} on the addresses of ${p.live.name}, which moves to ${p.live.slug}-v${p.live.version || 1}. The keys of the live version reach the next one, its alerts follow.`}>
          {p.schedule && (
            <div className="alert info row between">
              <span>
                Planned {fmtRelative(p.schedule.at)} ({fmtDate(p.schedule.at)}), by {p.schedule.by}.
              </span>
              <button className="btn sm" onClick={() => run('publication.unschedule', undefined, 'Planned switch canceled')}>
                Cancel
              </button>
            </div>
          )}
          {blocked && (
            <div className="alert error stack tight">
              <strong>The next version has blocking checks:</strong>
              <ul style={{ margin: 0, paddingLeft: 18 }}>
                {blocked.map((c) => (
                  <li key={c.id}>
                    {c.label}: {c.detail}
                  </li>
                ))}
              </ul>
              <div className="row" style={{ gap: 8 }}>
                <button className="btn sm danger" onClick={() => switchNow(true)}>
                  Switch anyway
                </button>
              </div>
            </div>
          )}
          <div className="grid cols-3">
            <Field label="The version it replaces">
              <Select value={grace} onChange={setGrace} options={GRACE} />
            </Field>
            <Field label="Switch now">
              <button className="btn primary" onClick={() => switchNow(false)}>
                <Icon name="refresh" />
                Switch to v{p.candidate.version}
              </button>
            </Field>
            <Field label="Or plan it" hint="Run by the gateway at that time, if the checks pass.">
              <div className="row" style={{ gap: 6 }}>
                <input className="input" type="datetime-local" value={at} onChange={(e) => setAt(e.target.value)} />
                <button className="btn" disabled={!at || new Date(at).getTime() < Date.now() + 60000} onClick={plan}>
                  Plan
                </button>
              </div>
            </Field>
          </div>
          <div className="row end">
            <button
              className="btn sm ghost"
              onClick={() => confirm({ title: `Discard v${p.candidate.version}?`, message: `${p.candidate.name} is deleted, with the copies made for it.`, danger: true, confirmLabel: 'Discard' }).then((ok) => ok && run('publication.discard', undefined, 'Next version discarded'))}
            >
              <Icon name="trash" />
              Discard the next version
            </button>
          </div>
        </Card>
      )}

      {(p.history || []).length > 0 && (
        <Card title="History">
          <table className="table compact">
            <tbody>
              {p.history.map((h, i) => (
                <tr key={i}>
                  <td className="nowrap faint small" title={fmtDate(h.at)}>
                    {fmtRelative(h.at)}
                  </td>
                  <td>
                    <strong>{HISTORY[h.kind] || h.kind}</strong>
                    {h.version ? <span className="faint small">{` v${h.version}`}</span> : null}
                    {h.forced ? (
                      <Badge kind="warning" className="small">
                        forced
                      </Badge>
                    ) : null}
                    {h.planned_for && <div className="faint small">for {fmtDate(h.planned_for)}</div>}
                    {h.reason && <div className="faint small">{h.reason}</div>}
                    {h.tools && (h.tools.added || []).length > 0 && <div className="faint small">new tools: {h.tools.added.join(', ')}</div>}
                    {h.plugins && (h.plugins.missing || []).length > 0 && <div className="faint small">without the plugins: {pluginNames(h.plugins.missing)}</div>}
                    {h.plugins && (h.plugins.changed || []).length > 0 && <div className="faint small">plugins with other settings: {pluginNames(h.plugins.changed)}</div>}
                  </td>
                  <td className="faint small">{h.by}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </Card>
      )}
    </fieldset>
  );
}

export function usePublication(workspace, server) {
  return useAsync(() => backend.run('publication.get', workspace.id, { sid: server.id }), [workspace.id, server.id]);
}
