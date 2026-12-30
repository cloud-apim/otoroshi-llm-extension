import { useEffect, useMemo, useRef, useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Badge, Empty, ErrorAlert, Field, Loading, Modal, PageHeader, SecretInput, Select, TextArea, TextInput, useAsync, useToast } from '../components/ui';
import { Conditions, freeOffersOn, TryFreeButton } from '../components/freeoffers';
import { Icon } from '../components/icons';
import { QuotaLimit } from '../components/quota';
import { backend } from '../lib/backend';
import { bootstrap } from '../lib/bootstrap';
import { callbackFor, EFFORTS, effortOf, missingFields, readKeys } from '../lib/freeoffers';
import { initials } from '../lib/format';
import { Link, useRouter } from '../lib/router';

const STATUS = {
  added: ['positive', 'Connected'],
  updated: ['positive', 'Key replaced'],
  ready: ['positive', 'Connected'],
  refused: ['negative', 'Key refused'],
  unavailable: ['warning', 'Not connected'],
};

// what a sign in needs when it comes back, kept in this tab only
const signinKey = (wsId, offerId) => `ai-studio-signin-${wsId}-${offerId}`;

export function FreeProvidersPage() {
  const { workspace } = useWorkspace();
  const write = useCan()('config:write');
  const [adding, setAdding] = useState(null);
  const [signing, setSigning] = useState(null);
  const [pasted, setPasted] = useState('');
  const [filter, setFilter] = useState('');
  const data = useAsync(() => (freeOffersOn() ? backend.run('freeOffers.list', workspace.id) : Promise.resolve(null)), [workspace.id]);
  const offers = (data.data && data.data.offers) || [];
  const connected = offers.filter((o) => o.connection);
  const read = useMemo(() => readKeys(pasted, offers), [pasted, data.data]);

  const { query, navigate } = useRouter();
  const returned = useRef(false);
  // back from the sign in at a provider, with a code that is good once
  useEffect(() => {
    if (!data.data || !query.signin || returned.current) return;
    returned.current = true;
    const offer = offers.find((o) => o.id === query.signin);
    const stored = JSON.parse(sessionStorage.getItem(signinKey(workspace.id, query.signin)) || 'null');
    sessionStorage.removeItem(signinKey(workspace.id, query.signin));
    navigate(`/workspaces/${workspace.id}/free-providers`, { replace: true });
    if (!offer) return;
    const valid = stored && query.code && stored.state === query.state;
    setSigning({ offer, returned: true, code: valid ? query.code : null, verifier: valid ? stored.code_verifier : null });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [data.data, query.signin]);

  if (!freeOffersOn()) {
    return (
      <div className="content">
        <div className="card">
          <Empty title="Free providers are turned off">The administrator of this gateway turned them off.</Empty>
        </div>
      </div>
    );
  }

  const needle = filter.trim().toLowerCase();
  const shown = offers.filter((o) => !needle || o.name.toLowerCase().includes(needle) || (o.models || []).some((m) => m.toLowerCase().includes(needle)));
  const open = (offer) => (offer.connect && !offer.connection ? setSigning({ offer }) : setAdding([{ offer, token: '', fields: {} }]));
  const done = () => data.reload();

  return (
    <div className="content">
      <PageHeader title="Free providers" description="Connect the free offers of the providers. The studio goes from one account to the next when a limit is reached.">
        {data.data && data.data.model && (
          <Link className="btn primary" to={`/workspaces/${workspace.id}/chat?model=${encodeURIComponent(data.data.model)}`}>
            Chat with the free models
          </Link>
        )}
        {write && data.data && connected.length === 0 && <TryFreeButton workspace={workspace} className="btn primary" />}
      </PageHeader>
      <ErrorAlert error={data.error} />
      {data.loading && !data.data && <Loading />}

      {data.data && write && (
        <div className="card mb">
          <h2>Add the accounts you have</h2>
          <p className="desc" style={{ marginTop: 4 }}>
            Paste a key, several, or a whole <code>.env</code> file. The studio recognizes the free accounts in it, the rest stays in your browser.
          </p>
          <TextArea value={pasted} onChange={setPasted} rows={pasted.includes('\n') ? 6 : 2} placeholder={'GROQ_API_KEY=gsk_…'} spellCheck={false} autoComplete="off" />
          {pasted.trim() && (
            <div className="row between wrap" style={{ marginTop: 10 }}>
              <span className="small muted">
                {read.accounts.length > 0 ? `Recognized: ${read.accounts.map((a) => a.offer.name).join(', ')}` : 'No free account recognized'}
                {read.unknown.length > 0 && ` · ${read.unknown.length} not recognized`}
              </span>
              <button className="btn primary" disabled={read.accounts.length === 0 && !read.unknown.some((u) => u.token)} onClick={() => setAdding([...read.accounts, ...read.unknown.filter((u) => u.token).map((u) => ({ offer: null, token: u.token, fields: {} }))])}>
                Review and connect
              </button>
            </div>
          )}
        </div>
      )}

      {data.data && (
        <>
          <div className="row between mb">
            <input className="input search" style={{ maxWidth: 280 }} placeholder="Filter providers and models" value={filter} onChange={(e) => setFilter(e.target.value)} />
            <span className="muted small">
              {connected.length} connected of {offers.length} offers
            </span>
          </div>
          {shown.length === 0 && <Empty title="No offer matches this filter" />}
          {EFFORTS.map((effort) => {
            const group = shown.filter((o) => effortOf(o) === effort.id);
            if (group.length === 0) return null;
            return (
              <section key={effort.id} className="mb">
                <h2>{effort.label}</h2>
                <p className="muted small" style={{ margin: '2px 0 10px' }}>
                  {effort.hint}
                </p>
                <div className="offer-grid">
                  {group.map((offer) => (
                    <OfferCard key={offer.id} offer={offer} write={write} onOpen={() => open(offer)} onChange={data.reload} onKey={() => setAdding([{ offer, token: '', fields: {} }])} />
                  ))}
                </div>
              </section>
            );
          })}
          <p className="muted small">
            {data.data.credit} The offers of the providers change: check them on their site before relying on them.
          </p>
        </>
      )}

      {adding && (
        <AddAccountsModal
          workspace={workspace}
          offers={offers}
          initial={adding}
          onDone={done}
          onClose={(clear) => {
            setAdding(null);
            if (clear) setPasted('');
          }}
        />
      )}
      {signing && <SignInModal workspace={workspace} initial={signing} onDone={done} onClose={() => setSigning(null)} />}
    </div>
  );
}

function OfferCard({ offer, write, onOpen, onKey, onChange }) {
  const [more, setMore] = useState(false);
  const models = offer.models || [];
  const conn = offer.connection;
  return (
    <div className="card tight offer">
      <div className="row" style={{ gap: 12 }}>
        <span className="logo-chip">{initials(offer.name)}</span>
        <div className="grow" style={{ fontWeight: 500 }}>
          {offer.name}
        </div>
        {conn && (
          <Badge kind={conn.enabled ? 'positive' : ''} dot title={conn.accepted_by ? `Conditions accepted by ${conn.accepted_by}` : undefined}>
            {conn.enabled ? 'Connected' : 'Disabled'}
          </Badge>
        )}
      </div>
      <p className="small offer-text">{offer.offer}</p>
      {conn && <QuotaLimit connection={conn} onRetry={onChange} />}
      <div className="badges">
        {offer.trains_on_prompts === true && <Badge kind="warning">Trains on what you send</Badge>}
        {offer.trains_on_prompts === false && <Badge kind="positive">No training</Badge>}
        {offer.card_required === true && <Badge kind="warning">Card</Badge>}
        {offer.phone_required === true && <Badge kind="warning">Phone</Badge>}
        {offer.commercial_use === false && <Badge kind="warning">No commercial use</Badge>}
        {offer.tried && (
          <Badge kind="accent" title={`Tried with this gateway on ${offer.tried}`}>
            Tried by us
          </Badge>
        )}
      </div>
      {more && (
        <div className="small offer-more">
          {offer.limits && (
            <p>
              <b>Limits</b> {offer.limits}
            </p>
          )}
          <Conditions offer={offer} />
          {models.length > 0 && (
            <p className="muted">
              {models.slice(0, 8).join(', ')}
              {models.length > 8 ? ` and ${models.length - 8} more` : ''}
            </p>
          )}
          {offer.checked && <p className="faint">Checked on {String(offer.checked).slice(0, 10)}</p>}
        </div>
      )}
      <div className="row wrap offer-actions">
        {write && !(offer.start && conn) && (
          <button className={`btn sm ${conn ? '' : 'primary'}`} onClick={onOpen}>
            {conn ? 'Replace the key' : offer.connect ? 'Sign in' : offer.start ? 'Connect' : 'Add my key'}
          </button>
        )}
        {write && offer.connect && !conn && (
          <button className="btn sm ghost" onClick={onKey}>
            I have a key
          </button>
        )}
        {!offer.start && offer.keys_url && (
          <a className="btn sm ghost" href={offer.keys_url} target="_blank" rel="noreferrer">
            Get a key
            <Icon name="external" size={13} />
          </a>
        )}
        <div className="grow" />
        <button className="btn sm ghost" onClick={() => setMore(!more)}>
          {more ? 'Less' : 'Conditions'}
        </button>
      </div>
    </div>
  );
}

function Results({ results }) {
  return (
    <div className="offer-results">
      {results.map((r) => {
        const [kind, label] = STATUS[r.status] || ['', r.status];
        return (
          <div key={r.offer} className="row wrap" style={{ gap: 10 }}>
            <b>{r.name}</b>
            <Badge kind={kind}>{label}</Badge>
            {r.message && <span className="small muted">{r.message}</span>}
          </div>
        );
      })}
    </div>
  );
}

const isIn = (r) => ['added', 'updated', 'ready'].includes(r.status);

// The accounts about to be connected, each with what it needs and its conditions, accepted together
function AddAccountsModal({ workspace, offers, initial, onDone, onClose }) {
  const toast = useToast();
  const [accounts, setAccounts] = useState(initial);
  const [accept, setAccept] = useState(false);
  const [saving, setSaving] = useState(false);
  const [results, setResults] = useState(null);
  const several = accounts.length > 1;
  const update = (idx, patch) => setAccounts(accounts.map((a, i) => (i === idx ? { ...a, ...patch } : a)));
  const ids = accounts.map((a) => a.offer && a.offer.id).filter(Boolean);
  const complete = (a) => a.offer && (a.offer.start || a.token.trim()) && missingFields(a).length === 0;
  const ready = accounts.length > 0 && accounts.every(complete) && new Set(ids).size === ids.length;

  const connect = () => {
    setSaving(true);
    backend
      .run('freeOffers.add', workspace.id, { body: { accept: true, accounts: accounts.map((a) => ({ offer: a.offer.id, token: a.token.trim(), fields: a.fields })) } })
      .then((res) => {
        setResults(res.results);
        if (res.results.some(isIn)) onDone();
        // the ones that did not go through can be corrected
        setAccounts(accounts.filter((a) => res.results.some((r) => r.offer === a.offer.id && !isIn(r))));
      })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };
  const finished = results && accounts.length === 0;

  return (
    <Modal
      open
      onClose={() => onClose(finished)}
      title={several ? `Connect ${accounts.length} accounts` : `Connect ${accounts[0] && accounts[0].offer ? accounts[0].offer.name : results ? 'free accounts' : 'an account'}`}
      footer={
        finished ? (
          <button className="btn primary" onClick={() => onClose(true)}>
            Done
          </button>
        ) : (
          <>
            <button className="btn" onClick={() => onClose(false)}>
              {results ? 'Close' : 'Cancel'}
            </button>
            <button className="btn primary" disabled={!ready || !accept || saving} onClick={connect}>
              {saving ? 'Trying…' : results ? 'Try again' : 'Connect'}
            </button>
          </>
        )
      }
    >
      {results && <Results results={results} />}
      {accounts.map((account, idx) => (
        <div key={idx} className={several ? 'offer-account' : 'offer-account single'}>
          {!initial[0].offer || several ? (
            <div className="row between">
              {account.offer ? <b>{account.offer.name}</b> : <b className="mono">{`${account.token.slice(0, 6)}…`}</b>}
              <button className="btn sm ghost" onClick={() => setAccounts(accounts.filter((_, i) => i !== idx))}>
                Leave out
              </button>
            </div>
          ) : null}
          {!account.offer && (
            <Field label="Which provider is this key from?" hint="The studio does not try a key at several providers.">
              <Select value="" placeholder="Select a provider" onChange={(id) => update(idx, { offer: offers.find((o) => o.id === id) })} options={offers.filter((o) => !o.start && !ids.includes(o.id)).map((o) => ({ value: o.id, label: o.name }))} />
            </Field>
          )}
          {account.offer && !account.offer.start && (
            <Field
              label="API key"
              hint={
                account.offer.keys_url ? (
                  <a className="link" href={account.offer.keys_url} target="_blank" rel="noreferrer">
                    Get a key at {account.offer.name}
                  </a>
                ) : null
              }
            >
              <SecretInput value={account.token} onChange={(token) => update(idx, { token })} placeholder={(account.offer.prefixes || [])[0] ? `${account.offer.prefixes[0]}…` : ''} />
            </Field>
          )}
          {account.offer &&
            (account.offer.fields || []).map((f) => (
              <Field key={f.name} label={f.label}>
                <TextInput value={account.fields[f.name] || ''} onChange={(v) => update(idx, { fields: { ...account.fields, [f.name]: v.trim() } })} placeholder={f.placeholder} />
              </Field>
            ))}
          {account.offer && (several ? (
            <details className="small">
              <summary>Conditions</summary>
              <Conditions offer={account.offer} />
            </details>
          ) : (
            <div>
              <Conditions offer={account.offer} />
            </div>
          ))}
        </div>
      ))}
      {accounts.length > 0 && (
        <label className="check">
          <input type="checkbox" checked={accept} onChange={(e) => setAccept(e.target.checked)} />
          {several ? 'I accept the conditions of these providers, for this workspace' : 'I accept these conditions, for this workspace'}
        </label>
      )}
    </Modal>
  );
}

// A sign in at the provider, which gives the key to the studio: it comes back here by itself when it can, with a code to
// paste otherwise
function SignInModal({ workspace, initial, onDone, onClose }) {
  const toast = useToast();
  const { offer } = initial;
  const [accept, setAccept] = useState(false);
  const [busy, setBusy] = useState(false);
  const [code, setCode] = useState(initial.code || '');
  const [verifier, setVerifier] = useState(initial.verifier || null);
  const [results, setResults] = useState(null);
  const lost = initial.returned && !initial.verifier && !verifier;
  const callback = callbackFor(window.location, bootstrap.basePath, workspace.id, offer.id);

  const signIn = () => {
    setBusy(true);
    // opened before the answer: a tab opened after it is blocked by the browser
    const tab = callback ? null : window.open('about:blank', '_blank');
    backend
      .run('freeOffers.authorize', workspace.id, { offer: offer.id, body: callback ? { callback_url: callback } : {} })
      .then((res) => {
        if (callback) {
          sessionStorage.setItem(signinKey(workspace.id, offer.id), JSON.stringify({ code_verifier: res.code_verifier, state: res.state }));
          window.location.assign(res.url);
          return;
        }
        setVerifier(res.code_verifier);
        if (tab) {
          tab.opener = null;
          tab.location.replace(res.url);
        }
        setBusy(false);
      })
      .catch((e) => {
        if (tab) tab.close();
        toast.error(e);
        setBusy(false);
      });
  };

  const exchange = () => {
    setBusy(true);
    backend
      .run('freeOffers.exchange', workspace.id, { offer: offer.id, body: { accept: true, code: code.trim(), code_verifier: verifier } })
      .then((res) => {
        setResults(res.results);
        if (res.results.some(isIn)) onDone();
      })
      .catch((e) => {
        // a code is good once: another sign in is needed
        toast.error(e);
        setVerifier(null);
        setCode('');
      })
      .finally(() => setBusy(false));
  };

  return (
    <Modal
      open
      onClose={onClose}
      title={`Connect ${offer.name}`}
      footer={
        results ? (
          <button className="btn primary" onClick={onClose}>
            Done
          </button>
        ) : (
          <>
            <button className="btn" onClick={onClose}>
              Cancel
            </button>
            {verifier ? (
              <button className="btn primary" disabled={!accept || !code.trim() || busy} onClick={exchange}>
                {busy ? 'Connecting…' : 'Connect'}
              </button>
            ) : (
              <button className="btn primary" disabled={!accept || busy} onClick={signIn}>
                Sign in at {offer.name}
              </button>
            )}
          </>
        )
      }
    >
      {results ? (
        <Results results={results} />
      ) : (
        <>
          {lost && <div className="alert warning">This sign in was not finished. Start it again.</div>}
          {initial.returned && verifier && initial.code ? (
            <p>You are signed in at {offer.name}. Accept its conditions to connect the account.</p>
          ) : (
            <p>
              {offer.name} asks you to sign in, creating an account if you have none, then gives this workspace a key.{' '}
              {!callback && 'It shows a code to paste here.'}
            </p>
          )}
          {verifier && !initial.code && (
            <Field label="Code" hint={`Shown by ${offer.name} once you are signed in.`}>
              <TextInput value={code} onChange={setCode} autoFocus />
            </Field>
          )}
          <Conditions offer={offer} />
          <label className="check">
            <input type="checkbox" checked={accept} onChange={(e) => setAccept(e.target.checked)} />I accept these conditions, for this workspace
          </label>
        </>
      )}
    </Modal>
  );
}
