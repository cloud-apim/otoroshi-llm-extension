import { useEffect, useRef } from 'react';
import * as monaco from 'monaco-editor';
import EditorWorker from 'monaco-editor/editor/editor.worker?worker';
import JsonWorker from 'monaco-editor/language/json/json.worker?worker';
import CssWorker from 'monaco-editor/language/css/css.worker?worker';
import HtmlWorker from 'monaco-editor/language/html/html.worker?worker';
import TsWorker from 'monaco-editor/language/typescript/ts.worker?worker';

// Monaco from the bundle of the studio, never from a CDN: its workers are files of the build
self.MonacoEnvironment = {
  getWorker(_, label) {
    if (label === 'json') return new JsonWorker();
    if (label === 'css' || label === 'scss' || label === 'less') return new CssWorker();
    if (label === 'html' || label === 'handlebars' || label === 'razor') return new HtmlWorker();
    if (label === 'typescript' || label === 'javascript') return new TsWorker();
    return new EditorWorker();
  },
};

/**
 * Monaco on a value: the language, the theme of the studio, read only when asked. Loaded with the pages that edit
 * code only (see codearea.jsx).
 */
export default function MonacoEditor({ value, onChange, language = 'plaintext', readOnly = false, height = 480, theme = 'light' }) {
  const host = useRef(null);
  const editor = useRef(null);
  const latest = useRef(onChange);
  latest.current = onChange;

  useEffect(() => {
    editor.current = monaco.editor.create(host.current, {
      value: value || '',
      language,
      readOnly,
      theme: theme === 'dark' ? 'vs-dark' : 'vs',
      automaticLayout: true,
      minimap: { enabled: false },
      fontSize: 13,
      tabSize: 2,
      scrollBeyondLastLine: false,
      wordWrap: 'on',
      renderLineHighlight: 'line',
      fixedOverflowWidgets: true,
    });
    const sub = editor.current.onDidChangeModelContent(() => {
      if (latest.current) latest.current(editor.current.getValue());
    });
    return () => {
      sub.dispose();
      const model = editor.current.getModel();
      editor.current.dispose();
      if (model) model.dispose();
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // a value changed from outside (another file, a reset): the content follows, the cursor stays where it can
  useEffect(() => {
    const e = editor.current;
    if (e && value !== undefined && value !== e.getValue()) e.setValue(value || '');
  }, [value]);
  useEffect(() => {
    const model = editor.current && editor.current.getModel();
    if (model) monaco.editor.setModelLanguage(model, language);
  }, [language]);
  useEffect(() => {
    monaco.editor.setTheme(theme === 'dark' ? 'vs-dark' : 'vs');
  }, [theme]);
  useEffect(() => {
    if (editor.current) editor.current.updateOptions({ readOnly });
  }, [readOnly]);

  return <div ref={host} className="monaco-host" style={{ height }} />;
}
