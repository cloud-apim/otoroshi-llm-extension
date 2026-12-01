import { useState } from 'react';
import { Badge, CopyButton } from '../../components/ui';
import { fmtMs } from '../../lib/format';

// a json value, readable and copyable
export function JsonBlock({ value, maxHeight = 360 }) {
  const text = typeof value === 'string' ? value : JSON.stringify(value, null, 2);
  return (
    <div className="json-block">
      <CopyButton text={text} />
      <pre className="mono" style={{ maxHeight }}>
        {text}
      </pre>
    </div>
  );
}

// one block of the content of a tool result: text as text, an image as an image, anything else as its json
function ContentBlock({ block }) {
  if (block.type === 'text') return <pre className="mono result-text">{block.text}</pre>;
  if (block.type === 'image' && block.data) return <img className="result-image" alt="" src={`data:${block.mimeType || 'image/png'};base64,${block.data}`} />;
  return <JsonBlock value={block} />;
}

/**
 * The answer of a tool call: its content, its structured content, whether the tool failed, and the whole JSON-RPC
 * envelope on demand.
 */
export function ToolResult({ envelope }) {
  const [raw, setRaw] = useState(false);
  if (!envelope) return null;
  const { result, error } = envelope;
  return (
    <div className="stack tool-result">
      <div className="row between">
        <div className="row">
          {error ? <Badge kind="negative">JSON-RPC error {error.code}</Badge> : result && result.isError ? <Badge kind="negative">Tool error</Badge> : <Badge kind="positive">Success</Badge>}
          {envelope.duration_ms !== undefined && <span className="faint small">{fmtMs(envelope.duration_ms)}</span>}
        </div>
        <button className="btn sm ghost" onClick={() => setRaw(!raw)}>
          {raw ? 'Hide' : 'Show'} the JSON-RPC answer
        </button>
      </div>
      {error && <div className="alert error">{error.message}</div>}
      {result && Array.isArray(result.content) && result.content.map((b, i) => <ContentBlock key={i} block={b} />)}
      {result && result.structuredContent && (
        <div className="stack tight">
          <span className="label-small">Structured content</span>
          <JsonBlock value={result.structuredContent} />
        </div>
      )}
      {raw && <JsonBlock value={envelope} />}
    </div>
  );
}
