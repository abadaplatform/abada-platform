import React, { useMemo, useState } from 'react';
import { Plus, Trash2, Wrench } from 'lucide-react';
import type { ToolPolicy } from '@/lib/apl/toolServers';
import { useSnapshotHistory } from '@/lib/history/useSnapshotHistory';
import {
  type Idempotency, type ServerTool, type ToolServerModel, addTool, patchServer, patchTool, readToolServer, removeTool, renameTool,
  setToolPolicy, toolServerProblems,
} from '@/lib/resources/toolServerModel';
import { Prop, Segmented, ToolButton, inputClass, smallInputClass } from '../DesignerControls';
import { YamlCodeEditor } from '../entity/YamlCodeEditor';
import { ResourceEditorFrame } from './ResourceEditorFrame';

type View = 'design' | 'split' | 'code';

interface ToolServerEditorProps {
  /** The YAML as stored. It is only rewritten where something is changed. */
  initialSource: string;
  location: string;
  onSave: (source: string, name: string) => Promise<void>;
  onClose: () => void;
}

const EMPTY: ToolServerModel = { name: '', description: '', url: '', credential: '', tools: [] };
const POLICIES: { value: ToolPolicy; label: string }[] = [
  { value: 'read', label: 'Reads only' },
  { value: 'write', label: 'Changes data' },
  { value: 'approval_required', label: 'Needs approval' },
];
const POLICY_HINT: Record<ToolPolicy, string> = {
  read: 'No side effects: agents call it freely.',
  write: 'Agents call it without asking.',
  approval_required: 'A person approves each call, with its exact arguments, before it runs.',
};

/** A text written when the field is left, for values that are parsed or that name something. */
const CommitInput: React.FC<{ id?: string; label?: string; value: string; placeholder?: string; mono?: boolean; onCommit: (value: string) => void }> = ({
  id, label, value, placeholder, mono, onCommit,
}) => {
  const [draft, setDraft] = useState<string | null>(null);
  const commit = () => {
    if (draft !== null && draft !== value) onCommit(draft);
    setDraft(null);
  };
  return (
    <input id={id} aria-label={label} value={draft ?? value} placeholder={placeholder} className={`${inputClass} ${mono ? 'font-mono' : ''}`}
      onChange={(event) => setDraft(event.target.value)} onBlur={commit}
      onKeyDown={(event) => { if (event.key === 'Enter') commit(); }} />
  );
};

const ToolCard: React.FC<{
  tool: ServerTool; id: string; duplicate: (name: string) => boolean;
  onChange: (next: (source: string) => string, coalesceKey?: string) => void;
  onRename: (name: string) => void;
}> = ({ tool, id, duplicate, onChange, onRename }) => {
  const [refused, setRefused] = useState<string | null>(null);
  return (
    <fieldset data-tool={tool.name} className="grid grid-cols-[minmax(0,1fr)] gap-2.5 rounded-lg border border-hairline bg-mocha p-3">
      <legend className="sr-only">{tool.name}</legend>
      <div className="flex items-center gap-2">
        <CommitInput label="Tool name" mono value={tool.name} onCommit={(name) => {
          const next = name.trim();
          setRefused(duplicate(next) ? `Another tool is already named ${next}.` : null);
          if (next && !duplicate(next)) onRename(next);
        }} />
        <ToolButton label={`Remove ${tool.name}`} large onClick={() => onChange((source) => removeTool(source, tool.name))}><Trash2 className="h-3.5 w-3.5" /></ToolButton>
      </div>
      {refused && <p className="text-[11px] text-desert-rose">{refused}</p>}
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
        <Segmented value={tool.policy} options={POLICIES} onChange={(policy) => onChange((source) => setToolPolicy(source, tool, policy))} />
        <span className="text-[11px] text-sand">{POLICY_HINT[tool.policy]}</span>
      </div>
      {tool.policy === 'approval_required' && (
        <div className="grid gap-2.5 sm:grid-cols-[minmax(0,1fr)_auto]">
          <Prop label="Who approves" htmlFor={`${id}-approvers`} hint="Groups, separated by commas. A process can name them instead.">
            <CommitInput id={`${id}-approvers`} value={tool.approvers.join(', ')} placeholder="finance" onCommit={(value) => onChange((source) =>
              patchTool(source, tool.name, { approvers: value.split(',').map((group) => group.trim()).filter(Boolean) }))} />
          </Prop>
          <Prop label="Late after" htmlFor={`${id}-sla`}>
            <span className="flex items-center gap-1.5 text-[12px] text-linen">
              <input id={`${id}-sla`} type="number" min={1} className={smallInputClass} value={tool.approvalSlaHours ?? ''} placeholder="–"
                onChange={(event) => onChange((source) => patchTool(source, tool.name,
                  { approval_sla_hours: Number(event.target.value) > 0 ? Number(event.target.value) : undefined }), `${tool.name}-sla`)} />
              hours
            </span>
          </Prop>
        </div>
      )}
      {tool.policy !== 'read' && (
        <Prop label="If a crash interrupts the call" htmlFor={`${id}-idempotency`}>
          <select id={`${id}-idempotency`} className={inputClass} value={tool.idempotency ?? ''}
            onChange={(event) => onChange((source) => patchTool(source, tool.name, { idempotency: event.target.value as Idempotency }))}>
            {!tool.idempotency && <option value="">Choose…</option>}
            <option value="none">Never send it again; a person checks what happened</option>
            <option value="key">Send it again: the server recognises a repeated call by its key</option>
          </select>
        </Prop>
      )}
      <Prop label="Description" htmlFor={`${id}-description`}>
        <input id={`${id}-description`} className={inputClass} value={tool.description}
          onChange={(event) => onChange((source) => patchTool(source, tool.name, { description: event.target.value }), `${tool.name}-description`)} />
      </Prop>
    </fieldset>
  );
};

/**
 * Designs an MCP tool server: where it is, and which of its tools agents may use
 * under which policy. The form and the YAML edit one text.
 */
export const ToolServerEditor: React.FC<ToolServerEditorProps> = ({ initialSource, location, onSave, onClose }) => {
  const history = useSnapshotHistory(initialSource);
  const { present: source, set } = history;
  const read = useMemo(() => readToolServer(source), [source]);
  const [lastModel, setLastModel] = useState<ToolServerModel>(read.model ?? EMPTY);
  if (read.model && read.model !== lastModel) setLastModel(read.model);
  const model = read.model ?? lastModel;
  const broken = read.error !== undefined;
  const [view, setView] = useState<View>(() => (broken ? 'code' : window.innerWidth >= 1100 ? 'split' : 'design'));
  const [notice, setNotice] = useState<string | null>(null);
  const problems = useMemo(() => (broken ? [] : toolServerProblems(model)), [broken, model]);

  const change = (next: (text: string) => string, coalesceKey?: string) => {
    if (broken) return;
    try {
      set(next(source), coalesceKey);
      setNotice(null);
    } catch {
      setNotice('This part of the YAML (an anchor or alias) can only be changed in the Code view.');
    }
  };
  const server = (key: 'name' | 'description' | 'url' | 'credential', value: string) => change((text) => patchServer(text, { [key]: value }), key);

  return (
    <ResourceEditorFrame
      label="Tool server designer"
      icon={<Wrench className="h-4 w-4 shrink-0 text-saffron" />}
      title={<span className="truncate text-[14px] font-semibold text-linen">{model.name || 'New tool server'}</span>}
      location={location}
      dirty={source !== initialSource}
      history={history}
      saveLabel="Save server"
      blocked={broken ? 'fix the YAML first.' : problems[0] ?? null}
      onSave={() => onSave(source, model.name)}
      onClose={onClose}
      controls={<Segmented value={view} onChange={setView} options={[
        { value: 'design', label: 'Design' }, { value: 'split', label: 'Split' }, { value: 'code', label: 'Code' },
      ]} />}
      status={read.error !== undefined ? <span className="text-desert-rose">Line {read.line + 1}: {read.error}. The form shows the last version that did read.</span>
        : notice ?? problems[0] ?? 'The engine checks the server when you save it.'}
    >
      <div className={`grid h-full min-h-0 ${view === 'split' ? 'grid-rows-2 lg:grid-cols-2 lg:grid-rows-1' : ''}`}>
        {view !== 'code' && (
          <main inert={broken} className={`min-h-0 overflow-y-auto p-4 ${broken ? 'opacity-50' : ''}`}>
            <div className="mx-auto grid max-w-[680px] grid-cols-[minmax(0,1fr)] gap-3">
              <div className="grid gap-3 sm:grid-cols-2">
                <Prop label="Name" htmlFor="tool-server-name" hint="Agents call a tool as name/tool. Unique in the project.">
                  <input id="tool-server-name" autoFocus={!model.name} className={`${inputClass} font-mono`} value={model.name} placeholder="payments"
                    onChange={(event) => server('name', event.target.value.toLowerCase().replace(/\s+/g, '_').replace(/[^a-z0-9_-]/g, ''))} />
                </Prop>
                <Prop label="Credential" htmlFor="tool-server-credential" hint="The name of a project tool credential, never the secret. Empty if none.">
                  <input id="tool-server-credential" className={`${inputClass} font-mono`} value={model.credential}
                    onChange={(event) => server('credential', event.target.value.trim())} />
                </Prop>
              </div>
              <Prop label="Address" htmlFor="tool-server-url" hint="An MCP server over streamable HTTP. It must use https, except on localhost.">
                <input id="tool-server-url" type="url" className={`${inputClass} font-mono`} value={model.url} placeholder="https://payments.example.com/mcp"
                  onChange={(event) => server('url', event.target.value.trim())} />
              </Prop>
              <Prop label="Description" htmlFor="tool-server-description">
                <input id="tool-server-description" className={inputClass} value={model.description}
                  onChange={(event) => server('description', event.target.value)} />
              </Prop>
              <section aria-label="Tools" className="grid grid-cols-[minmax(0,1fr)] gap-2.5 border-t border-hairline pt-3">
                <div className="flex items-center justify-between gap-2">
                  <h4 className="text-[12.5px] font-semibold text-linen">Tools agents may use</h4>
                  <button type="button" onClick={() => change((text) => addTool(text, model))}
                    className="flex h-7 items-center gap-1.5 rounded-md border border-hairline bg-mocha px-2.5 text-[12px] text-linen hover:bg-mocha-hover">
                    <Plus className="h-3.5 w-3.5" /> Add a tool
                  </button>
                </div>
                {model.tools.length === 0 && (
                  <p className="rounded-lg border border-dashed border-hairline px-3 py-5 text-center text-[12px] text-sand">
                    No tool yet. A tool of the server that is not listed here is denied to agents.
                  </p>
                )}
                {model.tools.map((tool, index) => (
                  <ToolCard key={index} id={`tool-${index}`} tool={tool} onChange={change}
                    duplicate={(name) => name !== tool.name && model.tools.some((other) => other.name === name)}
                    onRename={(name) => change((text) => renameTool(text, model, tool.name, name))} />
                ))}
              </section>
            </div>
          </main>
        )}
        {view !== 'design' && (
          <section aria-label="YAML" className={`min-h-0 min-w-0 overflow-hidden ${view === 'split' ? 'border-t border-hairline lg:border-l lg:border-t-0' : ''}`}>
            <YamlCodeEditor value={source} label="Tool server YAML" onChange={(text) => set(text, 'code')} onUndo={history.undo} onRedo={history.redo}
              problems={read.error !== undefined ? [{ line: read.line, message: read.error }] : []} />
          </section>
        )}
      </div>
    </ResourceEditorFrame>
  );
};
