import { useState } from 'react';
import { useStudio } from '../App';
import { ErrorAlert, Loading, Modal, useAsync, useToast } from './ui';
import { Icon } from './icons';
import { backend } from '../lib/backend';
import { bootstrap } from '../lib/bootstrap';
import { conditionsOf } from '../lib/freeoffers';
import { useRouter } from '../lib/router';

// the free offers are there when the gateway serves them (an older one, another edition) and did not turn them off
export const freeOffersOn = () => !!backend.freeOffers && bootstrap.config.free_offers === true;

export function Conditions({ offer }) {
  return (
    <>
      <ul className="conditions">
        {conditionsOf(offer).map((line) => (
          <li key={line}>{line}</li>
        ))}
      </ul>
      {(offer.terms_url || offer.docs_url) && (
        <a className="link small" href={offer.terms_url || offer.docs_url} target="_blank" rel="noreferrer">
          {offer.terms_url ? `Terms of ${offer.name}` : `About this offer at ${offer.name}`} <Icon name="external" size={12} />
        </a>
      )}
    </>
  );
}

// Free models in two clicks: this button, then the conditions to accept. It opens a chat with them, in `workspace` when
// there is one, in one made for it otherwise
export function TryFreeButton({ workspace, className = 'btn', children = 'Try free models' }) {
  const [open, setOpen] = useState(false);
  if (!freeOffersOn()) return null;
  return (
    <>
      <button className={className} onClick={() => setOpen(true)}>
        <Icon name="sparkles" />
        {children}
      </button>
      {open && <TryFreeModal workspace={workspace} onClose={() => setOpen(false)} />}
    </>
  );
}

function TryFreeModal({ workspace, onClose }) {
  const studio = useStudio();
  const toast = useToast();
  const { navigate } = useRouter();
  const [starting, setStarting] = useState(false);
  const offers = useAsync(() => backend.freeOffers.list(), []);
  const offer = ((offers.data && offers.data.offers) || []).find((o) => o.start);

  const start = () => {
    setStarting(true);
    backend.freeOffers
      .start({ accept: true, ...(workspace ? { workspace: workspace.id } : {}) })
      .then((res) => {
        studio.reloadWorkspaces();
        onClose();
        navigate(`/workspaces/${res.workspace.id}/chat${res.model ? `?model=${encodeURIComponent(res.model)}` : ''}`);
      })
      .catch((e) => {
        toast.error(e);
        setStarting(false);
      });
  };

  return (
    <Modal
      open
      onClose={onClose}
      title="Try free models"
      footer={
        <>
          <button className="btn" onClick={onClose}>
            Cancel
          </button>
          <button className="btn primary" disabled={!offer || starting} onClick={start}>
            {starting ? 'Starting…' : 'Accept and start chatting'}
          </button>
        </>
      }
    >
      {offers.loading && <Loading />}
      <ErrorAlert error={offers.error} />
      {offers.data && !offer && <p>No free model works without an account at the moment.</p>}
      {offer && (
        <>
          <p>
            Free models are served by <b>{offer.name}</b>, without an account and without a key. By starting, you accept its conditions:
          </p>
          <Conditions offer={offer} />
          <p className="muted small">
            {workspace ? 'They are added to this workspace.' : 'A workspace is created for them, delete it whenever you want.'} You can then add free accounts of other providers, for more models and higher limits.
          </p>
        </>
      )}
    </Modal>
  );
}
