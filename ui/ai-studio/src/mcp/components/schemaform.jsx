import { useEffect, useMemo, useState } from 'react';
import { Field, Segmented } from '../../components/ui';

// The kind of input a property of a json schema gets: an enum a select, a boolean a checkbox, a number a number,
// a string a text, anything else (objects, arrays, unions) its json.
export function fieldKind(schema = {}) {
  if (Array.isArray(schema.enum)) return 'enum';
  const types = Array.isArray(schema.type) ? schema.type.filter((t) => t !== 'null') : [schema.type];
  if (types.length !== 1) return 'json';
  switch (types[0]) {
    case 'boolean':
      return 'boolean';
    case 'number':
    case 'integer':
      return 'number';
    case 'string':
      return 'string';
    default:
      return 'json';
  }
}

// the first values of a form: the defaults of the schema, the first value of a required enum, the seed given
export function initialValues(schema = {}, seed = {}) {
  const props = schema.properties || {};
  const required = schema.required || [];
  const values = {};
  Object.entries(props).forEach(([name, p]) => {
    const kind = fieldKind(p);
    let v = seed[name] !== undefined ? seed[name] : p.default;
    if (v === undefined && kind === 'enum' && required.includes(name)) v = p.enum[0];
    if (v === undefined) return;
    values[name] = kind === 'json' ? JSON.stringify(v, null, 2) : v;
  });
  return values;
}

// The arguments of a call from the values of the form, or the error that keeps it from being made
export function buildArgs(schema = {}, values = {}) {
  const props = schema.properties || {};
  const required = schema.required || [];
  const args = {};
  for (const [name, p] of Object.entries(props)) {
    const kind = fieldKind(p);
    const raw = values[name];
    const empty = raw === undefined || raw === null || raw === '';
    if (empty) {
      if (required.includes(name) && kind !== 'boolean') return { error: `'${name}' is required` };
      if (kind === 'boolean' && required.includes(name)) args[name] = false;
      continue;
    }
    if (kind === 'number') {
      const n = Number(raw);
      if (Number.isNaN(n)) return { error: `'${name}' must be a number` };
      args[name] = p.type === 'integer' || (Array.isArray(p.type) && p.type.includes('integer')) ? Math.trunc(n) : n;
    } else if (kind === 'json') {
      try {
        args[name] = JSON.parse(raw);
      } catch (e) {
        return { error: `'${name}' is not valid json` };
      }
    } else {
      args[name] = raw;
    }
  }
  return { args };
}

/**
 * The arguments of a tool, as a form built from its input schema or as raw json. `seed` (with `seedKey`) fills it
 * again, the structured content an app sent back for instance.
 */
export function SchemaForm({ schema, onSubmit, busy, seed, seedKey, submitLabel = 'Call the tool' }) {
  const props = (schema && schema.properties) || {};
  const required = (schema && schema.required) || [];
  const [mode, setMode] = useState(Object.keys(props).length ? 'form' : 'json');
  const [values, setValues] = useState(() => initialValues(schema, seed));
  const [raw, setRaw] = useState('{}');
  const [error, setError] = useState(null);

  useEffect(() => {
    setValues(initialValues(schema, seed || {}));
    setRaw(JSON.stringify(seed || {}, null, 2));
    setError(null);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [schema, seedKey]);

  const fields = useMemo(() => Object.entries(props), [props]);
  const set = (name, v) => setValues((s) => ({ ...s, [name]: v }));

  const switchTo = (next) => {
    if (next === 'json') {
      const built = buildArgs(schema, values);
      setRaw(JSON.stringify(built.args || {}, null, 2));
    } else {
      try {
        setValues(initialValues(schema, JSON.parse(raw || '{}')));
      } catch (e) {
        // the form keeps its values
      }
    }
    setMode(next);
  };

  const submit = () => {
    if (mode === 'json') {
      try {
        const parsed = JSON.parse(raw || '{}');
        setError(null);
        onSubmit(parsed);
      } catch (e) {
        setError('the arguments are not valid json');
      }
    } else {
      const built = buildArgs(schema, values);
      if (built.error) setError(built.error);
      else {
        setError(null);
        onSubmit(built.args);
      }
    }
  };

  return (
    <div className="stack schema-form">
      <div className="row between">
        <span className="muted small">{fields.length === 0 ? 'This tool takes no argument.' : `${fields.length} argument${fields.length > 1 ? 's' : ''}`}</span>
        <Segmented
          options={[
            { value: 'form', label: 'Form' },
            { value: 'json', label: 'JSON' },
          ]}
          value={mode}
          onChange={switchTo}
        />
      </div>
      {mode === 'form' ? (
        fields.map(([name, p]) => {
          const kind = fieldKind(p);
          const label = (
            <>
              <span className="mono">{name}</span>
              {required.includes(name) && <span className="required"> *</span>}
            </>
          );
          return (
            <Field key={name} label={label} hint={p.description}>
              {kind === 'enum' && (
                <select className="input" value={values[name] ?? ''} onChange={(e) => set(name, e.target.value)}>
                  {!required.includes(name) && <option value="">—</option>}
                  {p.enum.map((v) => (
                    <option key={String(v)} value={v}>
                      {String(v)}
                    </option>
                  ))}
                </select>
              )}
              {kind === 'boolean' && (
                <label className="check">
                  <input type="checkbox" checked={!!values[name]} onChange={(e) => set(name, e.target.checked)} />
                  {values[name] ? 'true' : 'false'}
                </label>
              )}
              {kind === 'number' && <input className="input" type="number" value={values[name] ?? ''} onChange={(e) => set(name, e.target.value)} />}
              {kind === 'string' && <input className="input" value={values[name] ?? ''} onChange={(e) => set(name, e.target.value)} placeholder={p.format || ''} />}
              {kind === 'json' && <textarea className="mono" rows={4} value={values[name] ?? ''} onChange={(e) => set(name, e.target.value)} placeholder={JSON.stringify(p.type || 'json')} />}
            </Field>
          );
        })
      ) : (
        <textarea className="mono" rows={10} value={raw} onChange={(e) => setRaw(e.target.value)} />
      )}
      {error && <div className="alert error">{error}</div>}
      <div className="row">
        <button className="btn primary" disabled={busy} onClick={submit}>
          {busy ? 'Calling…' : submitLabel}
        </button>
      </div>
    </div>
  );
}
