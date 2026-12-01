import { lazy, Suspense, useMemo, useRef } from 'react';
import { useStudio } from '../App';

// Monaco, loaded with the first page that edits code
const MonacoEditor = lazy(() => import('./monaco'));

// the language of a file, by its name
export function languageOf(name = '') {
  const ext = name.split('.').pop().toLowerCase();
  return { html: 'html', htm: 'html', css: 'css', js: 'javascript', mjs: 'javascript', json: 'json', md: 'markdown', svg: 'xml', xml: 'xml', ts: 'typescript' }[ext] || 'plaintext';
}

// a plain editor while Monaco loads: line numbers, tab indents
function PlainCodeArea({ value, onChange, readOnly, height }) {
  const gutter = useRef(null);
  const lines = useMemo(() => (value || '').split('\n').length, [value]);
  const onKeyDown = (e) => {
    if (e.key !== 'Tab' || readOnly) return;
    e.preventDefault();
    const el = e.target;
    const { selectionStart: start, selectionEnd: end } = el;
    onChange(`${value.substring(0, start)}  ${value.substring(end)}`);
    requestAnimationFrame(() => {
      el.selectionStart = el.selectionEnd = start + 2;
    });
  };
  return (
    <div className="code-area" style={height ? { height } : undefined}>
      <pre ref={gutter} className="code-gutter mono" aria-hidden="true">
        {Array.from({ length: lines }, (_, i) => i + 1).join('\n')}
      </pre>
      <textarea
        className="mono"
        spellCheck={false}
        value={value}
        readOnly={readOnly}
        onKeyDown={onKeyDown}
        onScroll={(e) => {
          if (gutter.current) gutter.current.scrollTop = e.target.scrollTop;
        }}
        onChange={(e) => onChange(e.target.value)}
      />
    </div>
  );
}

// a code editor: Monaco, in the theme of the studio
export function CodeArea({ value, onChange, readOnly, height = 560, language = 'plaintext' }) {
  const studio = useStudio();
  return (
    <Suspense fallback={<PlainCodeArea value={value} onChange={onChange} readOnly={readOnly} height={height} />}>
      <MonacoEditor value={value} onChange={onChange} readOnly={readOnly} height={height} language={language} theme={(studio && studio.theme) || 'light'} />
    </Suspense>
  );
}
