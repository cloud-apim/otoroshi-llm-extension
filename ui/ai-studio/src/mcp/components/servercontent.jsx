import { useState } from "react";
import { useCan, useWorkspace } from "../App";
import {
  Badge,
  Card,
  ErrorAlert,
  Field,
  LinesInput,
  Loading,
  NumberInput,
  Segmented,
  Select,
  TextArea,
  TextInput,
  Toggle,
  useAsync,
  useToast,
} from "../../components/ui";
import { Icon } from "../../components/icons";
import { backend } from "../../lib/backend";
import { Link } from "../../lib/router";
import { PROMPT_KINDS } from "../pages/Prompts";

// a name clients call: letters, digits, _ - .
const slugOf = (name) =>
  (name || "")
    .toLowerCase()
    .normalize("NFD")
    .replace(/[̀-ͯ]/g, "")
    .replace(/[^a-z0-9_.-]+/g, "_")
    .replace(/^_+|_+$/g, "")
    .slice(0, 128);

const refOf = (entry) => entry.prompt_ref || entry.template_ref || null;

// what a client sees of the server: its prompts or its resources, once saved
function Seen({ preview, render }) {
  return (
    <Card
      title="What a client sees"
      description="Once saved, with what its sources serve."
    >
      {preview.loading && <Loading />}
      <ErrorAlert error={preview.error} />
      {preview.data && render(preview.data)}
    </Card>
  );
}

/////////////////////////////////////////////////////////////////////////////////////////////////
// prompts
/////////////////////////////////////////////////////////////////////////////////////////////////

function ServedPrompt({
  entry,
  prompt,
  onChange,
  onRemove,
  write,
  defaultOpen,
}) {
  const [open, setOpen] = useState(!!defaultOpen);
  const set = (patch) => onChange({ ...entry, ...patch });
  const declared = entry.arguments.map((a) => a.name);
  const used = prompt ? prompt.arguments : [];
  const missing = used.filter((a) => !declared.includes(a));
  const setArg = (idx, patch) =>
    set({
      arguments: entry.arguments.map((a, i) =>
        i === idx ? { ...a, ...patch } : a,
      ),
    });
  return (
    <div className={`source-exposure ${open ? "open" : "folded"}`}>
      <div className="row between source-head" onClick={() => setOpen(!open)}>
        <div className="row" style={{ gap: 10, minWidth: 0 }}>
          <span className={`fold-chevron ${open ? "open" : ""}`}>
            <Icon name="chevron" />
          </span>
          <div style={{ minWidth: 0 }}>
            <span className="mono">{entry.name || "unnamed"}</span>{" "}
            {entry.title && <span className="faint small">{entry.title}</span>}
            <div className="faint small truncate">
              {prompt ? (
                `${prompt.name} · ${(PROMPT_KINDS.find((k) => k.value === prompt.kind) || {}).label}`
              ) : (
                <span className="warning-text">
                  Its prompt is gone: clients do not see it any more.
                </span>
              )}
            </div>
          </div>
        </div>
        <div
          className="row"
          style={{ gap: 8 }}
          onClick={(e) => e.stopPropagation()}
        >
          {missing.length > 0 && (
            <Badge kind="warning">
              {missing.length} argument{missing.length === 1 ? "" : "s"} to
              declare
            </Badge>
          )}
          <span className="faint small nowrap mono">
            {entry.arguments
              .map((a) => `${a.name}${a.required ? "" : "?"}`)
              .join(", ") || "no argument"}
          </span>
          {prompt && (
            <Link
              className="btn sm ghost"
              to={`/workspaces/${prompt.workspace}/prompts/${prompt.id}`}
            >
              Open the prompt
            </Link>
          )}
          {write && (
            <button
              className="btn sm ghost"
              onClick={onRemove}
              title="Stop serving it"
            >
              <Icon name="trash" />
            </button>
          )}
        </div>
      </div>
      {open && (
        <>
          <div className="grid cols-2">
            <Field
              label="Name"
              hint="What clients ask for: letters, digits, _ - ."
            >
              <TextInput
                className="mono"
                value={entry.name}
                onChange={(name) => set({ name })}
              />
            </Field>
            <Field label="Title" hint="What users see in their client.">
              <TextInput
                value={entry.title || ""}
                onChange={(title) => set({ title })}
              />
            </Field>
          </div>
          <Field label="Description">
            <TextInput
              value={entry.description || ""}
              onChange={(description) => set({ description })}
            />
          </Field>
          {entry.prompt_ref && (
            <Field
              label="Sent as"
              hint="The text of the prompt is one message."
            >
              <Segmented
                options={[
                  { value: "user", label: "User message" },
                  { value: "assistant", label: "Assistant message" },
                ]}
                value={entry.role || "user"}
                onChange={(role) => set({ role })}
              />
            </Field>
          )}
          <Field
            label="Arguments"
            hint="What the user gives: its placeholders are filled with them."
          >
            {entry.arguments.length === 0 ? (
              <div className="faint small">None: it takes no argument.</div>
            ) : (
              <table className="table compact">
                <thead>
                  <tr>
                    <th>Name</th>
                    <th>Description (what the user reads)</th>
                    <th>Required</th>
                    <th />
                  </tr>
                </thead>
                <tbody>
                  {entry.arguments.map((a, idx) => (
                    <tr key={idx}>
                      <td className="mono small">
                        {a.name}
                        {!used.includes(a.name) && prompt && (
                          <Badge
                            kind="warning"
                            title="The prompt does not use it"
                          >
                            unused
                          </Badge>
                        )}
                      </td>
                      <td>
                        <TextInput
                          className="small"
                          value={a.description || ""}
                          onChange={(description) =>
                            setArg(idx, { description })
                          }
                          placeholder="The city of the trip"
                        />
                      </td>
                      <td>
                        <input
                          type="checkbox"
                          checked={!!a.required}
                          onChange={(e) =>
                            setArg(idx, { required: e.target.checked })
                          }
                        />
                      </td>
                      <td>
                        <button
                          className="btn sm ghost"
                          onClick={() =>
                            set({
                              arguments: entry.arguments.filter(
                                (_, i) => i !== idx,
                              ),
                            })
                          }
                        >
                          <Icon name="x" />
                        </button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
            {missing.length > 0 && (
              <div className="row" style={{ gap: 6 }}>
                <span className="warning-text small">
                  The prompt uses{" "}
                  <span className="mono">{missing.join(", ")}</span>, not
                  declared here.
                </span>
                <button
                  className="btn sm"
                  onClick={() =>
                    set({
                      arguments: [
                        ...entry.arguments,
                        ...missing.map((name) => ({ name, required: true })),
                      ],
                    })
                  }
                >
                  Add {missing.length === 1 ? "it" : "them"}
                </button>
              </div>
            )}
          </Field>
        </>
      )}
    </div>
  );
}

export function PromptsTab({ server, onSaved }) {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const write = can("config:write");
  const prompts = useAsync(
    () => backend.run("prompts.list", workspace.id),
    [workspace.id],
  );
  const preview = useAsync(
    () =>
      backend.run("servers.preview", workspace.id, {
        sid: server.id,
        body: {},
      }),
    [workspace.id, server.id],
  );
  const [entries, setEntries] = useState(() =>
    server.prompts.map((p) => ({ ...p, arguments: p.arguments || [] })),
  );
  const [saving, setSaving] = useState(false);
  const all = (prompts.data || []).map((p) => ({
    ...p,
    workspace: workspace.id,
  }));
  const byId = (id) => all.find((p) => p.id === id);
  const served = entries.filter(refOf);
  const written = entries.filter((e) => !refOf(e));

  const add = (id) => {
    const p = byId(id);
    if (!p) return;
    let name = slugOf(p.name) || "prompt";
    while (entries.some((e) => e.name === name)) name = `${name}_2`;
    setEntries([
      ...entries,
      {
        name,
        title: p.name,
        description: p.description || "",
        arguments: p.arguments.map((a) => ({ name: a, required: true })),
        messages: [],
        ...(p.kind === "prompt"
          ? { prompt_ref: p.id }
          : { template_ref: p.id }),
      },
    ]);
  };
  const save = () => {
    setSaving(true);
    backend
      .run("servers.update", workspace.id, {
        sid: server.id,
        body: { prompts: entries },
      })
      .then((saved) => {
        toast.success("Prompts saved");
        onSaved(saved);
        preview.reload();
      })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };
  return (
    <div className="stack">
      <Card
        title="Prompts"
        description="The prompts of the workspace this server offers: users pick them in their client (a slash command in Claude, a prompt in VS Code) and give their arguments."
        actions={
          write && all.length > 0 ? (
            <Select
              value=""
              onChange={(id) => id && add(id)}
              options={all.map((p) => ({
                value: p.id,
                label: `${p.name}${p.version ? ` (${p.version})` : ""}`,
              }))}
              placeholder="Add a prompt"
            />
          ) : null
        }
      >
        {all.length === 0 && prompts.data && (
          <div className="muted">
            No prompt in the workspace yet: write some in{" "}
            <Link to={`/workspaces/${workspace.id}/prompts`}>Prompts</Link>.
          </div>
        )}
        {served.length === 0 && all.length > 0 && (
          <div className="muted">This server offers no prompt yet.</div>
        )}
        <fieldset className="bare stack" disabled={!write}>
          {entries.map((e, idx) =>
            refOf(e) ? (
              <ServedPrompt
                key={idx}
                entry={e}
                defaultOpen={
                  !server.prompts.some(
                    (p) => p.name === e.name && refOf(p) === refOf(e),
                  )
                }
                prompt={byId(refOf(e))}
                write={write}
                onChange={(next) =>
                  setEntries(entries.map((x, i) => (i === idx ? next : x)))
                }
                onRemove={() => setEntries(entries.filter((_, i) => i !== idx))}
              />
            ) : null,
          )}
        </fieldset>
        {written.length > 0 && (
          <div className="faint small">
            Also served, written in the server itself (Otoroshi console):{" "}
            <span className="mono">
              {written.map((w) => w.name).join(", ")}
            </span>
            .
          </div>
        )}
      </Card>
      {write && (
        <div className="row">
          <button className="btn primary" disabled={saving} onClick={save}>
            {saving ? "Saving…" : "Save"}
          </button>
        </div>
      )}
      <Seen
        preview={preview}
        render={(d) => (
          <table className="table">
            <tbody>
              {d.prompts.map((p, i) => (
                <tr key={`${p.name}-${i}`}>
                  <td className="mono">{p.name}</td>
                  <td>{p.title}</td>
                  <td className="mono small">
                    {(p.arguments || [])
                      .map((a) => `${a.name}${a.required ? "" : "?"}`)
                      .join(", ")}
                  </td>
                  <td className="muted small">{p.description}</td>
                </tr>
              ))}
              {d.prompts.length === 0 && (
                <tr>
                  <td className="faint">No prompt</td>
                </tr>
              )}
            </tbody>
          </table>
        )}
      />
    </div>
  );
}

/////////////////////////////////////////////////////////////////////////////////////////////////
// resources
/////////////////////////////////////////////////////////////////////////////////////////////////

const SOURCES = [
  { value: "text", label: "Text" },
  { value: "file", label: "File" },
  { value: "url", label: "URL" },
];
const MAX_FILE = 1024 * 1024;

const sourceOf = (r) => (r.url ? "url" : r.blob ? "file" : "text");
const sizeOfBase64 = (b) => Math.floor(((b || "").length * 3) / 4);
const fmtSize = (n) =>
  n > 1024 * 1024
    ? `${(n / 1024 / 1024).toFixed(1)} MB`
    : n > 1024
      ? `${Math.round(n / 1024)} KB`
      : `${n} B`;

function HeadersLines({ value, onChange }) {
  const [text, setText] = useState(() =>
    Object.entries(value || {})
      .map(([k, v]) => `${k}: ${v}`)
      .join("\n"),
  );
  return (
    <textarea
      className="mono"
      rows={2}
      value={text}
      placeholder={"Authorization: Bearer ${vault://local/docs-token}"}
      onChange={(e) => {
        setText(e.target.value);
        const headers = {};
        e.target.value.split("\n").forEach((line) => {
          const i = line.indexOf(":");
          if (i > 0)
            headers[line.substring(0, i).trim()] = line.substring(i + 1).trim();
        });
        onChange(headers);
      }}
    />
  );
}

function ResourceEditor({ resource, onChange, onRemove, write, defaultOpen }) {
  const [open, setOpen] = useState(!!defaultOpen);
  const set = (patch) => onChange({ ...resource, ...patch });
  const source = resource._source || sourceOf(resource);
  const setSource = (s) =>
    onChange({
      ...resource,
      _source: s,
      text: s === "text" ? resource.text || "" : null,
      blob: s === "file" ? resource.blob || null : null,
      url: s === "url" ? resource.url || "" : null,
    });
  const pick = (file) => {
    if (!file) return;
    if (file.size > MAX_FILE) {
      set({
        _error: `${file.name} is ${fmtSize(file.size)}: 1 MB at most, serve a larger file from an URL`,
      });
      return;
    }
    const reader = new FileReader();
    reader.onload = () => {
      const data = String(reader.result);
      set({
        blob: data.substring(data.indexOf(",") + 1),
        mime_type:
          resource.mime_type || file.type || "application/octet-stream",
        _file: file.name,
        _error: null,
        name: resource.name || file.name,
      });
    };
    reader.readAsDataURL(file);
  };
  return (
    <div className={`source-exposure ${open ? "open" : "folded"}`}>
      <div className="row between source-head" onClick={() => setOpen(!open)}>
        <div className="row" style={{ gap: 10, minWidth: 0 }}>
          <span className={`fold-chevron ${open ? "open" : ""}`}>
            <Icon name="chevron" />
          </span>
          <div style={{ minWidth: 0 }}>
            <span className="mono">{resource.uri || "new resource"}</span>{" "}
            {resource.title && (
              <span className="faint small">{resource.title}</span>
            )}
            <div className="faint small truncate">{resource.description}</div>
          </div>
        </div>
        <div
          className="row"
          style={{ gap: 8 }}
          onClick={(e) => e.stopPropagation()}
        >
          <Badge>{(SOURCES.find((x) => x.value === source) || {}).label}</Badge>
          {resource.mime_type && (
            <span className="faint small mono nowrap">
              {resource.mime_type}
            </span>
          )}
          {write && (
            <button className="btn sm ghost" onClick={onRemove} title="Remove">
              <Icon name="trash" />
            </button>
          )}
        </div>
      </div>
      {open && (
        <>
          <div className="grid cols-2">
            <Field
              label="URI"
              hint="How clients read it: a scheme and a path (docs://travel/policy.md)."
            >
              <TextInput
                className="mono"
                value={resource.uri}
                onChange={(uri) => set({ uri })}
                placeholder="docs://travel/policy.md"
              />
            </Field>
            <Field label="Name">
              <TextInput
                value={resource.name || ""}
                onChange={(name) => set({ name })}
                placeholder="policy.md"
              />
            </Field>
            <Field label="Title" hint="What users see in their client.">
              <TextInput
                value={resource.title || ""}
                onChange={(title) => set({ title })}
                placeholder="Travel policy"
              />
            </Field>
            <Field label="MIME type">
              <TextInput
                className="mono"
                value={resource.mime_type || ""}
                onChange={(mime_type) => set({ mime_type })}
                placeholder="text/markdown"
              />
            </Field>
          </div>
          <Field
            label="Description"
            hint="What it holds: what clients and models read to decide whether to read it."
          >
            <TextInput
              value={resource.description || ""}
              onChange={(description) => set({ description })}
              placeholder="The rules of the agency: budgets, classes, approvals."
            />
          </Field>
          <Field label="Content">
            <Segmented options={SOURCES} value={source} onChange={setSource} />
          </Field>
          {source === "text" && (
            <Field hint="Served as it is. ${…} expressions of Otoroshi are evaluated when it is read.">
              <TextArea
                className="mono"
                rows={6}
                value={resource.text || ""}
                onChange={(text) => set({ text })}
                placeholder="# Travel policy"
              />
            </Field>
          )}
          {source === "file" && (
            <div className="row" style={{ gap: 10 }}>
              <label className="btn sm">
                <Icon name="upload" />
                {resource.blob ? "Replace the file" : "Pick a file"}
                <input
                  type="file"
                  hidden
                  disabled={!write}
                  onChange={(e) => pick(e.target.files && e.target.files[0])}
                />
              </label>
              {resource.blob ? (
                <span className="faint small">
                  {resource._file || "File"} ·{" "}
                  {fmtSize(sizeOfBase64(resource.blob))}
                </span>
              ) : (
                <span className="faint small">1 MB at most.</span>
              )}
            </div>
          )}
          {resource._error && (
            <div className="error small">{resource._error}</div>
          )}
          {source === "url" && (
            <div className="stack tight">
              <div className="row top" style={{ gap: 10 }}>
                <div className="grow">
                  <Field
                    label="URL"
                    hint="Read each time a client reads the resource. ${…} expressions are evaluated."
                  >
                    <TextInput
                      value={resource.url || ""}
                      onChange={(url) => set({ url })}
                      placeholder="https://docs.example.com/policy.md"
                    />
                  </Field>
                </div>
                <div style={{ width: 150 }}>
                  <Field label="Served as">
                    <Select
                      value={resource.url_as || "text"}
                      onChange={(url_as) => set({ url_as })}
                      options={[
                        { value: "text", label: "Text" },
                        { value: "blob", label: "Binary" },
                      ]}
                    />
                  </Field>
                </div>
                <div style={{ width: 130 }}>
                  <Field label="Timeout (ms)">
                    <NumberInput
                      value={resource.timeout || 30000}
                      onChange={(timeout) => set({ timeout })}
                    />
                  </Field>
                </div>
              </div>
              <Field label="Headers">
                <HeadersLines
                  value={resource.headers}
                  onChange={(headers) => set({ headers })}
                />
              </Field>
              <Field
                label="Pass the caller's token"
                hint="Replaces {input_token} in the URL and the headers with the token the client called with."
              >
                <Toggle
                  value={!!resource.forward_auth}
                  onChange={(forward_auth) => set({ forward_auth })}
                />
              </Field>
            </div>
          )}
        </>
      )}
    </div>
  );
}

// what is sent: the fields of a resource, without what the form keeps for itself
const resourceBody = (r) => {
  const { _source, _file, _error, ...rest } = r;
  return rest;
};

export function ResourcesTab({ server, onSaved }) {
  const { workspace } = useWorkspace();
  const can = useCan();
  const toast = useToast();
  const write = can("config:write");
  const preview = useAsync(
    () =>
      backend.run("servers.preview", workspace.id, {
        sid: server.id,
        body: {},
      }),
    [workspace.id, server.id],
  );
  const [resources, setResources] = useState(server.resources);
  const [hosts, setHosts] = useState(server.resource_fetch_allowed_hosts || []);
  const [saving, setSaving] = useState(false);
  const usesUrls = resources.some((r) => (r._source || sourceOf(r)) === "url");
  const save = () => {
    setSaving(true);
    backend
      .run("servers.update", workspace.id, {
        sid: server.id,
        body: {
          resources: resources.map(resourceBody),
          resource_fetch_allowed_hosts: hosts,
        },
      })
      .then((saved) => {
        toast.success("Resources saved");
        onSaved(saved);
        setResources(saved.resources);
        preview.reload();
      })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };
  return (
    <div className="stack">
      <Card
        title="Resources"
        description="What this server gives clients to read, apart from its apps and its sources: documents, guides, data files."
        actions={
          write ? (
            <button
              className="btn sm"
              onClick={() =>
                setResources([
                  ...resources,
                  {
                    uri: "",
                    name: "",
                    text: "",
                    _source: "text",
                    url_as: "text",
                    headers: {},
                    timeout: 30000,
                  },
                ])
              }
            >
              <Icon name="plus" />
              Add a resource
            </button>
          ) : null
        }
      >
        {resources.length === 0 && (
          <div className="muted">This server gives no resource of its own.</div>
        )}
        <fieldset className="bare stack" disabled={!write}>
          {resources.map((r, idx) => (
            <ResourceEditor
              key={idx}
              resource={r}
              defaultOpen={
                !r.uri || !server.resources.some((x) => x.uri === r.uri)
              }
              write={write}
              onChange={(next) =>
                setResources(resources.map((x, i) => (i === idx ? next : x)))
              }
              onRemove={() =>
                setResources(resources.filter((_, i) => i !== idx))
              }
            />
          ))}
        </fieldset>
      </Card>
      {(usesUrls || hosts.length > 0) && (
        <Card
          title="Hosts the URLs may reach"
          description="One per line, a regex each (docs\.example\.com). Empty: any host."
        >
          <fieldset className="bare" disabled={!write}>
            <LinesInput
              value={hosts}
              onChange={setHosts}
              rows={3}
              placeholder="docs\.example\.com"
            />
          </fieldset>
        </Card>
      )}
      {write && (
        <div className="row">
          <button className="btn primary" disabled={saving} onClick={save}>
            {saving ? "Saving…" : "Save"}
          </button>
        </div>
      )}
      <Seen
        preview={preview}
        render={(d) => (
          <table className="table">
            <tbody>
              {d.resources.map((r, i) => (
                <tr key={`${r.uri}-${i}`}>
                  <td className="mono small">
                    {r.uri}
                    {r.uri.startsWith("ui://") && (
                      <Badge kind="info">App</Badge>
                    )}
                  </td>
                  <td>{r.title || r.name}</td>
                  <td className="mono small faint">{r.mimeType}</td>
                  <td className="muted small">{r.description}</td>
                </tr>
              ))}
              {d.resources.length === 0 && (
                <tr>
                  <td className="faint">No resource</td>
                </tr>
              )}
            </tbody>
          </table>
        )}
      />
    </div>
  );
}
