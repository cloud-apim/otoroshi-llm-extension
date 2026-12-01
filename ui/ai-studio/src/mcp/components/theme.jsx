import { useEffect, useRef, useState } from 'react';
import { Icon } from '../../components/icons';

const THEME_OPTIONS = [
  { value: 'light', label: 'Light', icon: 'sun' },
  { value: 'dark', label: 'Dark', icon: 'moon' },
  { value: 'system', label: 'System', icon: 'monitor' },
];

// the theme menu of the top bar, the preference being the one of AI Studio (lib/theme.js)
export function ThemeMenu({ theme }) {
  const [open, setOpen] = useState(false);
  const ref = useRef(null);
  useEffect(() => {
    if (!open) return;
    const onClick = (e) => ref.current && !ref.current.contains(e.target) && setOpen(false);
    document.addEventListener('mousedown', onClick);
    return () => document.removeEventListener('mousedown', onClick);
  }, [open]);
  const current = THEME_OPTIONS.find((o) => o.value === theme.preference) || THEME_OPTIONS[2];
  return (
    <div className="menu" ref={ref}>
      <button className="theme-btn" onClick={() => setOpen(!open)} title={`Theme: ${current.label}`}>
        <Icon name={current.icon} />
      </button>
      {open && (
        <div className="menu-items">
          {THEME_OPTIONS.map((o) => (
            <button
              key={o.value}
              className={o.value === theme.preference ? 'active' : ''}
              onClick={() => {
                theme.choose(o.value);
                setOpen(false);
              }}
            >
              <Icon name={o.icon} />
              <span className="grow">{o.label}</span>
              {o.value === theme.preference && <Icon name="check" />}
            </button>
          ))}
        </div>
      )}
    </div>
  );
}
