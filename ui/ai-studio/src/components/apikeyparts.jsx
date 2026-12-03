// What the api key screens of AI Studio and MCP Studio share: who owns a key, and until when it works.

import { Badge } from './ui';
import { isExpired, ownerOf, validUntilOf } from '../lib/apikeys';
import { bootstrap } from '../lib/bootstrap';
import { fmtDate, fmtDay, fmtRelative } from '../lib/format';

export const OWNER_KINDS = [
  { value: 'me', label: 'Me' },
  { value: 'teammate', label: 'Teammate' },
  { value: 'workspace', label: 'Workspace' },
];

export const DAY = 24 * 3600 * 1000;

export const EXPIRIES = [
  { value: 'never', label: 'Never' },
  { value: '7', label: 'In 7 days' },
  { value: '30', label: 'In 30 days' },
  { value: '90', label: 'In 90 days' },
  { value: '365', label: 'In 1 year' },
  { value: 'date', label: 'On a date…' },
];

const pad = (n) => String(n).padStart(2, '0');

// the local day of a date, as the value of a date input
export function localDay(ts) {
  const d = new Date(ts);
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

// a key valid until a day works through the end of that day
function endOfDay(day) {
  const [y, m, d] = day.split('-').map(Number);
  return new Date(y, m - 1, d, 23, 59, 59, 999).getTime();
}

// the validUntil of the form: null for no expiration, undefined while no date is picked
export function expiryOf(form, apikey) {
  if (form.expiry === 'never') return null;
  if (form.expiry !== 'date') return Date.now() + Number(form.expiry) * DAY;
  if (!form.expiryDate) return undefined;
  const current = validUntilOf(apikey);
  // an untouched date keeps its exact time
  return current !== null && localDay(current) === form.expiryDate ? current : endOfDay(form.expiryDate);
}

export function Expiry({ apikey }) {
  const v = validUntilOf(apikey);
  if (v === null) return <span className="muted">never</span>;
  if (isExpired(apikey)) {
    return (
      <Badge kind="negative" title={`Expired on ${fmtDate(v)}`}>
        Expired
      </Badge>
    );
  }
  if (v - Date.now() < 7 * DAY) {
    return (
      <Badge kind="warning" title={fmtDate(v)}>
        {fmtRelative(v)}
      </Badge>
    );
  }
  return <span title={fmtDate(v)}>{fmtDay(v)}</span>;
}

export function ownerKindOf(apikey) {
  const owner = ownerOf(apikey);
  if (!apikey) return 'me';
  if (!owner) return 'workspace';
  return owner === bootstrap.user.email ? 'me' : 'teammate';
}

