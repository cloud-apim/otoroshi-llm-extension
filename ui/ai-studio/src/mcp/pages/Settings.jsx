import { useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Card, Field, PageHeader, Readonly, Select, TextInput, useAsync, useConfirm, useToast } from '../../components/ui';
import { backend } from '../../lib/backend';
import { chatApi } from '../lib/chat';
import { useRouter } from '../../lib/router';
import { threatStudio } from '../components/threatstudio';

export function SettingsPage() {
  const { workspace, reload, info } = useWorkspace();
  const withThreatStudio = !!(info && info.integrations && info.integrations.threat_studio);
  const can = useCan();
  const toast = useToast();
  const confirm = useConfirm();
  const { navigate } = useRouter();
  const [name, setName] = useState(workspace.name);
  const [description, setDescription] = useState(workspace.description || '');
  const [chatProvider, setChatProvider] = useState((workspace.settings && workspace.settings.chat_provider) || '');
  const providers = useAsync(() => (can('chat:use') ? chatApi.models(workspace.id) : Promise.resolve([])), [workspace.id]);
  const [saving, setSaving] = useState(false);
  const write = can('config:write');

  const save = () => {
    setSaving(true);
    backend
      .run('workspace.update', workspace.id, { body: { name, description, settings: { chat_provider: chatProvider || null } } })
      .then(() => {
        toast.success('Workspace saved');
        // its workspace of the Threat Studio follows its name
        if (withThreatStudio && name !== workspace.name) threatStudio.rename(workspace, name);
        reload();
      })
      .catch(toast.error)
      .finally(() => setSaving(false));
  };

  const remove = () =>
    confirm({
      title: `Delete ${workspace.name}?`,
      message: 'Its servers stop answering, and their routes, sources, functions, apps, keys, alerts and publications are deleted, with its workspace of the Threat Studio. This cannot be undone.',
      danger: true,
      confirmLabel: 'Delete the workspace',
    }).then((ok) => {
      if (!ok) return;
      backend
        .run('workspace.delete', workspace.id)
        // its workspace of the Threat Studio goes with it
        .then(() => (withThreatStudio ? threatStudio.remove(workspace) : null))
        .then(() => {
          toast.success('Workspace deleted');
          reload();
          navigate('/', { replace: true });
        })
        .catch(toast.error);
    });

  return (
    <div className="content">
      <PageHeader title="Settings" description="The name of the workspace, and where its entities live in Otoroshi." />
      <Card title="Workspace">
        <fieldset disabled={!write} className="bare stack">
          <Field label="Name">
            <TextInput value={name} onChange={setName} />
          </Field>
          <Field label="Description">
            <TextInput value={description} onChange={setDescription} />
          </Field>
          <Field label="Model of the chat" hint="What a new conversation of the test chat talks with.">
            <Select
              value={chatProvider}
              onChange={setChatProvider}
              placeholder="The first one available"
              options={(providers.data || []).map((p) => ({ value: p.id, label: p.model ? `${p.name} · ${p.model}` : p.name }))}
            />
          </Field>
          {write && (
            <div className="row">
              <button className="btn primary" disabled={!name.trim() || saving} onClick={save}>
                {saving ? 'Saving…' : 'Save'}
              </button>
            </div>
          )}
        </fieldset>
      </Card>
      <Card title="In Otoroshi" description="Every entity of the workspace carries these, which is how Otoroshi scopes them to the workspace.">
        <div className="grid cols-2">
          <Field label="Organization">
            <Readonly value={workspace.tenant} />
          </Field>
          <Field label="Team">
            <Readonly value={workspace.team_id} />
          </Field>
          <Field label="Workspace id">
            <Readonly value={workspace.id} />
          </Field>
          <Field label="Metadata">
            <Readonly value={`mcp_studio_workspace=${workspace.id}`} />
          </Field>
        </div>
      </Card>
      {can('workspace:delete') && (
        <Card title="Danger zone">
          <div className="row between">
            <span className="muted">Delete the workspace and everything it created.</span>
            <button className="btn danger" onClick={remove}>
              Delete the workspace
            </button>
          </div>
        </Card>
      )}
    </div>
  );
}
