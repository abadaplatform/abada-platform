import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { AnimatePresence, m } from 'motion/react';
import { AlertCircle, AlertTriangle, CheckCircle2, Database, Loader2, Redo2, Save, Undo2, X } from 'lucide-react';
import type { AplValidationIssue } from '@/api/apl';
import { EngineAPI } from '@/api/engine';
import { ProjectAPI } from '@/api/projects';
import { JsonViewer } from '@/components/json/JsonViewer';
import {
  type EntityFieldType, type EntityTypeModel, type NodePath, addChangeProcess, addField, entityKeyOf, fieldAt, fieldsAt, moveField,
  patchAt, patchMetadata, pointerLine, readEntityType, removeChangeProcess, removeField, renameField, setBusinessKey, setFieldType,
  toggleProcessField,
} from '@/lib/entity/entityTypeModel';
import { sampleEntity, sampleKey } from '@/lib/entity/entityTypeSample';
import { type EntityTypeUse, breakingChanges, nameUses, usesOfField, usesOfType } from '@/lib/entity/entityTypeUsage';
import { isEditableTarget, undoShortcut } from '@/lib/history/shortcuts';
import { useSnapshotHistory } from '@/lib/history/useSnapshotHistory';
import { backdrop, modal, useMotionVariants } from '@/lib/motion';
import { Segmented, ToolButton } from '../DesignerControls';
import { FieldList, DRAG_NEW_FIELD } from './FieldList';
import { FieldProperties, type LinkTarget } from './FieldProperties';
import { useProjectEntityTypes } from '../form/projectEntityTypes';
import { type ProjectProcess, TypeProperties } from './TypeProperties';
import { YamlCodeEditor } from './YamlCodeEditor';
import { FIELD_PALETTE, issueField, issueText, samePath } from './fieldTypes';
import { useEntityTypeCheck } from './useEntityTypeCheck';

type View = 'design' | 'split' | 'code' | 'preview';

interface EntityTypeEditorProps {
  projectId: string;
  /** The YAML as stored. It is only rewritten where something is changed. */
  initialSource: string;
  /** The resource being edited; absent for a new type. */
  resourceId?: string;
  /** Where the type lives, shown in the header. */
  location: string;
  /** Saves the source; a rejection keeps the editor open and shows its message. */
  onSave: (source: string, key: string) => Promise<void>;
  onClose: () => void;
}

const EMPTY: EntityTypeModel = { key: '', name: '', description: '', owner: '', fields: [], approvals: {}, processes: [], legalHoldAllowed: true };
const SPLIT_FROM = 1280;

const Confirm: React.FC<{ label: string; children: React.ReactNode; keep: string; go: string; onKeep: () => void; onGo: () => void }> = ({
  label, children, keep, go, onKeep, onGo,
}) => {
  const first = useRef<HTMLButtonElement>(null);
  useEffect(() => first.current?.focus(), []);
  return (
    <div role="alertdialog" aria-label={label}
      className="flex flex-wrap items-center gap-2 border-b border-saffron/35 bg-saffron/10 px-3 py-2 text-[12px] text-saffron">
      <span className="min-w-0 flex-1 basis-64">{children}</span>
      <button ref={first} type="button" onClick={onKeep}
        className="h-7 rounded-md border border-hairline bg-mocha px-2.5 text-linen hover:bg-mocha-hover">{keep}</button>
      <button type="button" onClick={onGo}
        className="h-7 rounded-md border border-desert-rose/50 bg-desert-rose/10 px-2.5 text-desert-rose hover:bg-desert-rose/20">{go}</button>
    </div>
  );
};

/**
 * The Entity Type designer (ADR-004, B1), laid out like the form designer: field
 * types on the left, the fields in the middle, properties on the right, and the
 * YAML beside them or behind a switch. Both sides edit one text: the graphical
 * view writes into it, and while the text does not parse the graphical view keeps
 * the last version that did and waits.
 */
export const EntityTypeEditor: React.FC<EntityTypeEditorProps> = ({ projectId, initialSource, resourceId, location, onSave, onClose }) => {
  const history = useSnapshotHistory(initialSource);
  const { present: source, set } = history;
  const read = useMemo(() => readEntityType(source), [source]);
  const saved = useMemo(() => readEntityType(initialSource).model, [initialSource]);
  const [lastModel, setLastModel] = useState<EntityTypeModel>(read.model ?? EMPTY);
  if (read.model && read.model !== lastModel) setLastModel(read.model);
  const model = read.model ?? lastModel;
  const broken = read.error !== undefined;

  const [view, setView] = useState<View>(() => (broken ? 'code' : window.innerWidth >= SPLIT_FROM ? 'split' : 'design'));
  const [selection, setSelection] = useState<NodePath | null>(null);
  const [closing, setClosing] = useState(false);
  const [pending, setPending] = useState<{ message: React.ReactNode; go: () => void } | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [saveError, setSaveError] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [reveal, setReveal] = useState<{ line: number } | null>(null);
  const [uses, setUses] = useState<EntityTypeUse[] | null>([]);
  const [processes, setProcesses] = useState<ProjectProcess[]>([]);
  const accepted = useRef(new Set<string>());
  const panelVariants = useMotionVariants(modal);
  const backdropVariants = useMotionVariants(backdrop);

  const check = useEntityTypeCheck(broken ? null : source, projectId, resourceId);
  const issues = check.issues;
  const errors = issues.filter((issue) => issue.severity === 'ERROR');
  const dirty = source !== initialSource;
  const breaking = useMemo(() => (saved && read.model ? breakingChanges(saved, read.model, uses ?? []) : []), [saved, read.model, uses]);
  const selected = selection && fieldAt(model, selection) ? selection : null;

  // The type itself is a target too (a company that owns companies), under the key being written.
  const { types } = useProjectEntityTypes(projectId);
  const linkTargets = useMemo<LinkTarget[]>(() => [
    ...(types ?? []).filter((type) => type.key !== saved?.key && type.key !== model.key),
    ...(model.key ? [model] : []),
  ].map((type) => ({ key: type.key, name: type.name || type.key })), [types, saved, model]);

  const savedKey = saved?.key;
  useEffect(() => {
    let live = true;
    ProjectAPI.documents(projectId)
      .then((documents) => { if (live) setProcesses(documents.filter((document) => document.status === 'ACTIVE').map((document) => ({ key: document.processKey, name: document.name }))); })
      .catch(() => { /* The list is a shortcut: a process key can still be typed. */ });
    if (resourceId && savedKey) {
      EngineAPI.getProcessDefinitions(projectId)
        .then((definitions) => { if (live) setUses(usesOfType(definitions, savedKey)); })
        .catch(() => { if (live) setUses(null); });
    }
    return () => { live = false; };
  }, [projectId, resourceId, savedKey]);

  const flash = useCallback((message: string) => {
    setNotice(message);
    window.setTimeout(() => setNotice((current) => (current === message ? null : current)), 3200);
  }, []);

  /** Runs a graphical change on the current text. */
  const change = useCallback((next: (text: string) => string, coalesceKey?: string) => {
    if (broken) return;
    try {
      set(next(source), coalesceKey);
    } catch {
      flash('This part of the YAML (an anchor or alias) can only be changed in the Code view.');
    }
  }, [broken, set, source, flash]);

  /** Asks before changing a field that deployed processes map; once per field. */
  const guarded = (path: NodePath, verb: string, go: () => void) => {
    const field = path.length === 2 ? fieldAt(model, path) : undefined;
    const users = field ? usesOfField(uses ?? [], field.name) : [];
    if (!field || users.length === 0 || accepted.current.has(field.name)) {
      go();
      return;
    }
    setPending({
      message: <><strong className="font-semibold">{nameUses(users)}</strong> {users.length === 1 ? 'maps' : 'map'} "{field.name}".
        Versions already deployed keep the current type. Before deploying again, {users.length === 1 ? 'its' : 'their'} mapping must follow, and a new type version is created. {verb} it?</>,
      go: () => {
        accepted.current.add(field.name);
        setPending(null);
        go();
      },
    });
  };

  const add = (type: EntityFieldType, listPath?: NodePath, index?: number) => {
    // A click in the palette adds after the selected field, next to its siblings.
    const target = listPath ?? (selected ? selected.slice(0, -1) : ['fields']);
    const at = index ?? (!listPath && selected ? Number(selected[selected.length - 1]) + 1 : undefined);
    change((text) => {
      const result = addField(text, model, target, type, at);
      setSelection(result.path);
      return result.source;
    });
  };
  const move = useCallback((path: NodePath, to: number) => {
    const count = fieldsAt(model, path.slice(0, -1)).length;
    if (to < 0 || to >= count) return;
    change((text) => {
      const result = moveField(text, path, to);
      setSelection(result.path);
      return result.source;
    });
  }, [change, model]);
  const remove = (path: NodePath) => guarded(path, 'Remove', () => {
    change((text) => removeField(text, model, path));
    setSelection(null);
  });

  const requestClose = useCallback(() => {
    if (dirty) setClosing(true);
    else onClose();
  }, [dirty, onClose]);

  const showIssue = (issue: AplValidationIssue) => {
    setSelection(issueField(issue));
    if (view === 'code' || view === 'split') setReveal({ line: pointerLine(source, issue.path) });
    else if (view === 'preview') setView('design');
  };

  const save = async () => {
    if (saving) return;
    if (read.error !== undefined) {
      flash('Fix the YAML before saving.');
      return;
    }
    if (check.state === 'done' && errors.length > 0) {
      flash(`Not saved: ${errors.length === 1 ? 'one problem has' : `${errors.length} problems have`} to be fixed first.`);
      return;
    }
    setSaving(true);
    setSaveError(null);
    try {
      await onSave(source, model.key);
    } catch (reason) {
      setSaveError(reason instanceof Error ? reason.message : String(reason));
      setSaving(false);
    }
  };

  // Keyboard: Esc closes (guarded), ⌘S saves, undo/redo outside text fields, arrows and Delete on a field row.
  const onKeyRef = useRef<(event: KeyboardEvent) => void>(() => undefined);
  useEffect(() => {
    onKeyRef.current = (event) => {
      if (event.key === 'Escape') {
        event.preventDefault();
        event.stopPropagation();
        if (pending) setPending(null);
        else if (closing) setClosing(false);
        else requestClose();
        return;
      }
      if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 's') {
        event.preventDefault();
        event.stopPropagation();
        void save();
        return;
      }
      const editable = isEditableTarget(event.target);
      const shortcut = undoShortcut(event);
      if (shortcut && !editable) {
        event.preventDefault();
        event.stopPropagation();
        if (shortcut === 'undo') history.undo(); else history.redo();
        return;
      }
      const row = event.target instanceof HTMLElement && event.target.closest('[data-entity-field]');
      if (editable || !row || !selected || broken) return;
      const at = Number(selected[selected.length - 1]);
      if (event.key === 'ArrowUp' || event.key === 'ArrowDown') {
        event.preventDefault();
        move(selected, event.key === 'ArrowUp' ? at - 1 : at + 1);
      } else if (event.key === 'Delete' || event.key === 'Backspace') {
        event.preventDefault();
        remove(selected);
      }
    };
  });
  useEffect(() => {
    const listener = (event: KeyboardEvent) => onKeyRef.current(event);
    window.addEventListener('keydown', listener, true);
    return () => window.removeEventListener('keydown', listener, true);
  }, []);

  // Keep focus on the selected row after a keyboard move.
  useEffect(() => {
    if (!selected || !document.activeElement?.closest('[data-entity-field]')) return;
    document.querySelector<HTMLElement>(`[data-entity-field="${selected.join('.')}"]`)?.focus();
  }, [source, selected]);

  const lineProblems = useMemo(() => {
    if (read.error !== undefined) return [{ line: read.line, message: read.error }];
    return check.state === 'done' && check.source === source
      ? check.issues.map((issue) => ({ line: pointerLine(source, issue.path), message: issueText(issue) })) : [];
  }, [read, check, source]);

  const changeName = (name: string) => change((text) => {
    // Until someone edits it, a new type's key follows its name.
    const follows = !resourceId && model.key === entityKeyOf(model.name);
    return patchMetadata(text, { name, ...(follows && entityKeyOf(name) && { key: entityKeyOf(name) }) });
  }, 'name');

  const designing = view === 'design' || view === 'split';
  const coding = view === 'code' || view === 'split';
  const grid = view === 'split' ? 'lg:grid-cols-[150px_minmax(0,1fr)_280px_minmax(320px,34%)]'
    : view === 'design' ? 'md:grid-cols-[200px_minmax(0,1fr)_300px]' : '';

  const status = broken ? <span className="text-desert-rose">Line {read.line! + 1}: {read.error}</span>
    : saveError ? <span className="text-desert-rose">Not saved: {saveError}</span>
      : notice ? <span className="text-linen">{notice}</span>
        : check.state === 'unavailable' ? <span className="text-sand">The engine could not check this type; it checks again on save.</span>
          : check.state === 'done' && errors.length === 0 ? <span className="flex items-center gap-1.5 text-sage-green"><CheckCircle2 className="h-3.5 w-3.5" /> Valid Entity Type</span>
            : check.state === 'done' ? <span className="flex items-center gap-1.5 text-desert-rose"><AlertCircle className="h-3.5 w-3.5" /> {errors.length === 1 ? '1 problem' : `${errors.length} problems`} to fix before saving</span>
              : <span className="flex items-center gap-1.5 text-sand"><Loader2 className="h-3.5 w-3.5 animate-spin" /> Checking with the engine…</span>;

  return createPortal(
    <AnimatePresence>
      <m.div key="entity-designer" variants={backdropVariants} initial="initial" animate="enter" exit="exit"
        className="fixed inset-0 z-[var(--elevation-drawer)] bg-black/70 p-2 sm:p-4" onMouseDown={(event) => {
          if (event.target === event.currentTarget) requestClose();
        }}>
        <m.div variants={panelVariants} role="dialog" aria-modal="true" aria-label="Entity Type designer"
          className="mx-auto flex h-full max-w-[1800px] flex-col overflow-hidden rounded-xl border border-hairline bg-charcoal shadow-2xl">
          <header className="flex flex-wrap items-center gap-2 border-b border-hairline bg-mocha-deep px-3 py-2">
            <Database className="h-4 w-4 shrink-0 text-mineral-teal" />
            <input aria-label="Entity Type name" value={model.name} disabled={broken} onChange={(event) => changeName(event.target.value)}
              className="w-56 max-w-[40vw] rounded border border-transparent bg-transparent px-1.5 py-0.5 text-[14px] font-semibold text-linen hover:border-hairline focus:border-hairline focus:outline-none" />
            {dirty && <span className="h-1.5 w-1.5 rounded-full bg-saffron" title="Unsaved changes" aria-label="Unsaved changes" />}
            <span className="hidden font-mono text-[11px] text-sand-dim md:inline">{location}</span>
            <span className="flex-1" />
            <ToolButton label="Undo (⌘Z)" onClick={history.undo} disabled={!history.canUndo} large><Undo2 className="h-3.5 w-3.5" /></ToolButton>
            <ToolButton label="Redo (⇧⌘Z)" onClick={history.redo} disabled={!history.canRedo} large><Redo2 className="h-3.5 w-3.5" /></ToolButton>
            <Segmented value={view} onChange={setView} options={[
              { value: 'design', label: 'Design' }, { value: 'split', label: 'Split' }, { value: 'code', label: 'Code' }, { value: 'preview', label: 'Preview' },
            ]} />
            <button type="button" onClick={requestClose}
              className="flex h-7 items-center gap-1.5 rounded-md px-2.5 text-[12px] text-sand hover:bg-mocha hover:text-linen">
              <X className="h-3.5 w-3.5" /> Close <kbd className="rounded border border-hairline-strong px-1 font-mono text-[10px]">Esc</kbd>
            </button>
            <button type="button" onClick={() => void save()} disabled={saving}
              className="flex h-7 items-center gap-1.5 rounded-md bg-mineral-teal px-3 text-[12px] font-semibold text-charcoal hover:bg-mineral-teal-bright disabled:opacity-50">
              <Save className="h-3.5 w-3.5" /> {saving ? 'Saving…' : 'Save type'}
            </button>
          </header>
          {closing && (
            <Confirm label="Unsaved changes" keep="Keep editing" go="Discard changes" onKeep={() => setClosing(false)} onGo={onClose}>
              <strong className="font-semibold">Unsaved changes.</strong> Close without saving them?
            </Confirm>
          )}
          {pending && (
            <Confirm label="Field in use" keep="Leave it" go="Change it" onKeep={() => setPending(null)} onGo={pending.go}>{pending.message}</Confirm>
          )}
          {broken && designing && (
            <div role="status" className="flex flex-wrap items-center gap-2 border-b border-desert-rose/35 bg-desert-rose/10 px-3 py-2 text-[12px] text-desert-rose">
              <span className="min-w-0 flex-1 basis-64">The YAML does not read right now, so the design shows the last version that did. Your text is kept; fix line {read.line! + 1} to go on.</span>
              <button type="button" onClick={() => { if (view === 'design') setView('code'); setReveal({ line: read.line! }); }}
                className="h-7 rounded-md border border-hairline bg-mocha px-2.5 text-linen hover:bg-mocha-hover">Go to the line</button>
            </div>
          )}
          <div className={`grid min-h-0 flex-1 grid-cols-1 overflow-y-auto lg:overflow-hidden ${view === 'design' ? 'md:overflow-hidden' : ''} ${designing ? 'auto-rows-max' : ''} ${view === 'split' ? 'lg:auto-rows-fr' : 'md:auto-rows-fr'} ${grid}`}>
            {designing && (
              <>
                <aside aria-label="Field types" inert={broken} className={`overflow-y-auto border-b border-hairline bg-mocha-deep p-3 md:border-r ${broken ? 'opacity-50' : ''}`}>
                  <div className="mb-1.5 text-[10.5px] font-semibold uppercase tracking-wider text-moss">Add a field</div>
                  <div className={`grid grid-cols-2 gap-1 ${view === 'split' ? 'lg:grid-cols-1' : ''}`}>
                    {FIELD_PALETTE.map((item) => (
                      <button key={item.type} type="button" draggable title={`Add: ${item.label}`} onClick={() => add(item.type)}
                        onDragStart={(event) => {
                          event.dataTransfer.setData(DRAG_NEW_FIELD, item.type);
                          event.dataTransfer.effectAllowed = 'copy';
                        }}
                        className="flex h-7 cursor-grab items-center gap-1.5 rounded-md border border-hairline bg-charcoal px-2 text-left text-[12px] text-linen-muted hover:border-mineral-teal/60 hover:text-linen">
                        <span className="w-5 shrink-0 text-center font-mono text-[10.5px] text-sand">{item.glyph}</span>
                        <span className="truncate">{item.label}</span>
                      </button>
                    ))}
                  </div>
                  <p className="mt-3 hidden text-[11px] leading-relaxed text-sand-dim md:block">
                    Click to add after the selected field, or drag into place. On a selected row, ↑ ↓ move it and Delete removes it.
                  </p>
                </aside>
                <main inert={broken} className={`min-h-0 overflow-y-auto bg-charcoal p-3 sm:p-4 ${broken ? 'opacity-50' : ''}`}
                  style={{ backgroundImage: 'radial-gradient(rgb(234 227 217 / 0.045) 1px, transparent 1px)', backgroundSize: '16px 16px' }}>
                  <div className="mx-auto max-w-[760px]">
                    <button type="button" onClick={() => setSelection(null)} aria-pressed={selected === null}
                      className={`mb-3 flex w-full flex-wrap items-center gap-x-4 gap-y-1 rounded-lg border bg-mocha px-3 py-2.5 text-left ${selected === null
                        ? 'border-mineral-teal ring-1 ring-inset ring-mineral-teal' : 'border-hairline hover:border-hairline-strong'}`}>
                      <span className="min-w-0 flex-1">
                        <span className="block truncate text-[13px] font-semibold text-linen">{model.name || 'Unnamed type'}</span>
                        <span className="block truncate text-[11px] text-sand">Key, approvals, change processes, retention</span>
                      </span>
                      <span className="text-right">
                        <span className="block text-[10.5px] text-sand">An entity will be named like</span>
                        <span className="block font-mono text-[12.5px] text-mineral-teal-bright">{sampleKey(model)}</span>
                      </span>
                    </button>
                    <FieldList model={model} selection={selected} issues={issues} uses={uses ?? []} onSelect={setSelection}
                      onAdd={add} onMove={move} onNotice={flash} />
                  </div>
                </main>
                <aside aria-label="Properties" inert={broken} className={`overflow-y-auto border-t border-hairline bg-mocha-deep p-3 md:border-l md:border-t-0 ${broken ? 'opacity-50' : ''}`}>
                  {selected ? (
                    <FieldProperties key={selected.join('.')} model={model} path={selected} issues={issues} uses={uses ?? []}
                      linkTargets={linkTargets}
                      onPatch={(path, patch, key) => change((text) => patchAt(text, path, patch), key)}
                      onRename={(path, name) => guarded(path, 'Rename', () => change((text) => renameField(text, model, path, name)))}
                      onType={(path, type) => guarded(path, 'Retype', () => change((text) => setFieldType(text, path, type)))}
                      onMove={move} onRemove={remove} />
                  ) : (
                    <TypeProperties model={model} issues={issues} processes={processes}
                      onMetadata={(patch, key) => change((text) => patchMetadata(text, patch), key)}
                      onBusinessKey={(value, key) => change((text) => setBusinessKey(text, value), key)}
                      onPatch={(path, patch, key) => change((text) => patchAt(text, path, patch), key)}
                      onAddProcess={(key) => change((text) => addChangeProcess(text, key))}
                      onRemoveProcess={(index) => change((text) => removeChangeProcess(text, index))}
                      onToggleProcessField={(index, field) => change((text) => toggleProcessField(text, model, index, field))} />
                  )}
                </aside>
              </>
            )}
            {coding && (
              <section aria-label="YAML" className={`min-h-0 min-w-0 overflow-hidden ${view === 'split' ? 'border-t border-hairline lg:border-l lg:border-t-0' : ''}`}>
                <YamlCodeEditor value={source} label="Entity Type YAML" problems={lineProblems} reveal={reveal}
                  onChange={(text) => { setSaveError(null); set(text, 'code'); }} onUndo={history.undo} onRedo={history.redo} />
              </section>
            )}
            {view === 'preview' && (
              <main className="flex min-h-0 flex-col gap-2 bg-charcoal p-3 sm:p-5">
                <p className="text-[12px] text-sand">
                  What a sealed entity of this type will hold. The values are invented; <span className="font-mono">pii</span> fields are stored encrypted.
                </p>
                <JsonViewer data={sampleEntity(model, uses?.[0]?.processKey)} label="entity fields" defaultDepth={3} />
              </main>
            )}
          </div>
          <footer className="flex max-h-[30%] flex-col gap-1 overflow-y-auto border-t border-hairline bg-mocha-deep px-3 py-1.5 text-[11.5px]">
            <div className="flex flex-wrap items-center gap-x-4 gap-y-1" aria-live="polite">
              {status}
              {uses === null && <span className="text-sand">Could not read which deployed processes use this type.</span>}
              {breaking.length > 0 && (
                <span className="flex min-w-0 items-start gap-1.5 text-saffron">
                  <AlertTriangle className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                  <span>To update before deploying again: {breaking.map((item) => `${nameUses(item.uses)}: ${item.message}`).join('; ')}.</span>
                </span>
              )}
            </div>
            {!broken && errors.length > 0 && (
              <ul aria-label="Problems" className="grid gap-0.5">
                {errors.map((issue, index) => (
                  <li key={index}>
                    <button type="button" onClick={() => showIssue(issue)}
                      className={`w-full truncate rounded px-1.5 py-0.5 text-left hover:bg-mocha ${samePath(selected, issueField(issue) ?? []) ? 'text-linen' : 'text-sand hover:text-linen'}`}>
                      <span className="font-mono text-[10.5px] text-sand-dim">{fieldAt(model, issueField(issue) ?? [])?.name ?? issue.path}</span> {issueText(issue)}
                    </button>
                  </li>
                ))}
              </ul>
            )}
          </footer>
        </m.div>
      </m.div>
    </AnimatePresence>,
    document.body,
  );
};
