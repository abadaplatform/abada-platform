import React, { useEffect, useState } from 'react';
import { ArrowDown, ArrowUp, Settings2, Trash2 } from 'lucide-react';
import type { AplValidationIssue } from '@/api/apl';
import {
  CLASSIFICATIONS, type EntityField, type EntityFieldType, type EntityTypeModel, FIELD_NAME, FIELD_TYPES, type NodePath, fieldAt, fieldsAt,
} from '@/lib/entity/entityTypeModel';
import { type EntityTypeUse, nameUses, usesOfField } from '@/lib/entity/entityTypeUsage';
import { Prop, ToolButton, inputClass } from '../DesignerControls';
import { CLASSIFICATION_INFO, issueText, issuesUnder, paletteOf } from './fieldTypes';

export interface LinkTarget { key: string; name: string }

interface FieldPropertiesProps {
  model: EntityTypeModel;
  path: NodePath;
  issues: AplValidationIssue[];
  uses: EntityTypeUse[];
  /** The project's Entity Types, which a link may point to. */
  linkTargets: LinkTarget[];
  /** Sets values under a node of the document; an empty value removes the entry. */
  onPatch: (path: NodePath, patch: Record<string, unknown>, coalesceKey?: string) => void;
  onRename: (path: NodePath, name: string) => void;
  onType: (path: NodePath, type: EntityFieldType) => void;
  onMove: (path: NodePath, to: number) => void;
  onRemove: (path: NodePath) => void;
}

/** The field name: a draft while typing, applied on Enter or when leaving, so references are renamed once. */
const NameInput: React.FC<{ name: string; taken: string[]; onRename: (name: string) => void }> = ({ name, taken, onRename }) => {
  const [draft, setDraft] = useState(name);
  useEffect(() => setDraft(name), [name]);
  const used = draft !== name && taken.includes(draft);
  const invalid = !FIELD_NAME.test(draft) || used;
  const commit = () => { if (!invalid && draft !== name) onRename(draft); };
  return (
    <Prop label="Name" htmlFor="entity-field-name"
      hint={used ? <span className="text-desert-rose">Another field is already named "{draft}".</span>
        : invalid ? <span className="text-desert-rose">Lowercase letters, digits and _, starting with a letter.</span>
          : 'The name processes map their data to.'}>
      <input id="entity-field-name" className={`${inputClass} font-mono ${invalid ? 'border-desert-rose' : ''}`} value={draft}
        onChange={(event) => setDraft(event.target.value.toLowerCase().replace(/[\s-]+/g, '_').replace(/[^a-z0-9_]/g, '').slice(0, 64))}
        onKeyDown={(event) => { if (event.key === 'Enter') commit(); }}
        onBlur={commit} />
    </Prop>
  );
};

const valuesOf = (draft: string): string[] => draft.split('\n').map((line) => line.trim()).filter(Boolean);

/** One value per line. The draft keeps blank lines while typing; the document never holds them. */
const ValuesInput: React.FC<{ id: string; values: string[]; onChange: (values: string[]) => void }> = ({ id, values, onChange }) => {
  const [draft, setDraft] = useState(values.join('\n'));
  const joined = values.join('\n');
  useEffect(() => setDraft((current) => (valuesOf(current).join('\n') === joined ? current : joined)), [joined]);
  return (
    <textarea id={id} rows={Math.min(8, Math.max(3, draft.split('\n').length))} value={draft}
      className={`${inputClass} h-auto resize-y py-1.5 font-mono leading-relaxed`}
      onChange={(event) => { setDraft(event.target.value); onChange(valuesOf(event.target.value)); }} />
  );
};

const NumberInput: React.FC<{ id: string; label: string; value?: number; onChange: (value: number | undefined) => void }> = ({ id, label, value, onChange }) => (
  <Prop label={label} htmlFor={id}>
    <input id={id} type="number" step="any" className={inputClass} value={value ?? ''}
      onChange={(event) => onChange(event.target.value === '' ? undefined : Number(event.target.value))} />
  </Prop>
);

const TypeSelect: React.FC<{ id: string; value: EntityFieldType; exclude?: EntityFieldType; onChange: (type: EntityFieldType) => void }> = ({ id, value, exclude, onChange }) => (
  <select id={id} className={inputClass} value={value} onChange={(event) => onChange(event.target.value as EntityFieldType)}>
    {FIELD_TYPES.filter((type) => type !== exclude).map((type) => <option key={type} value={type}>{paletteOf(type).label} ({type})</option>)}
  </select>
);

/** Which Entity Type a link points to; a key that is not in the project yet stays visible. */
const LinkTargetSelect: React.FC<{ id: string; value?: string; targets: LinkTarget[]; onChange: (key: string) => void }> = ({ id, value, targets, onChange }) => (
  <Prop label="Links to" htmlFor={id}
    hint="The link keeps the version signed when it was made. The process fills it with the variable of a step that attaches or creates an entity.">
    <select id={id} className={inputClass} value={value ?? ''} onChange={(event) => onChange(event.target.value)}>
      <option value="" disabled>Choose an entity type</option>
      {value && !targets.some((target) => target.key === value) && <option value={value}>{value} (not in this project)</option>}
      {targets.map((target) => <option key={target.key} value={target.key}>{target.name} ({target.key})</option>)}
    </select>
  </Prop>
);

export const FieldProperties: React.FC<FieldPropertiesProps> = ({
  model, path, issues, uses, linkTargets, onPatch, onRename, onType, onMove, onRemove,
}) => {
  const field = fieldAt(model, path);
  if (!field) return null;
  const siblings = fieldsAt(model, path.slice(0, -1));
  const index = Number(path[path.length - 1]);
  const users = path.length === 2 ? usesOfField(uses, field.name) : [];
  const itemPath = [...path, 'items'];
  const set = (name: keyof EntityField, value: unknown, coalesce = false) =>
    onPatch(path, { [name]: value }, coalesce ? `${path.join('.')}.${name}` : undefined);
  // Sub-fields show their own problems.
  const own = issuesUnder(issues, path).filter((issue) => !/^(\/items)?\/fields\/\d/.test((issue.path ?? '').slice(path.join('/').length + 1)));

  return (
    <div className="grid gap-3">
      <div className="flex items-center gap-1">
        <h4 className="flex min-w-0 flex-1 items-center gap-2 text-[12.5px] font-semibold text-linen">
          <Settings2 className="h-3.5 w-3.5 shrink-0 text-mineral-teal" /> <span className="truncate font-mono">{field.name || 'unnamed'}</span>
        </h4>
        <ToolButton label="Move up (↑)" disabled={index === 0} onClick={() => onMove(path, index - 1)}><ArrowUp className="h-3 w-3" /></ToolButton>
        <ToolButton label="Move down (↓)" disabled={index === siblings.length - 1} onClick={() => onMove(path, index + 1)}><ArrowDown className="h-3 w-3" /></ToolButton>
        <ToolButton label="Remove field (Delete)" onClick={() => onRemove(path)}><Trash2 className="h-3 w-3" /></ToolButton>
      </div>
      {own.length > 0 && (
        <ul className="grid gap-1 rounded-md border border-desert-rose/40 bg-desert-rose/10 px-2 py-1.5 text-[11.5px] text-desert-rose">
          {own.map((issue, at) => <li key={at}>{issueText(issue)}</li>)}
        </ul>
      )}
      {users.length > 0 && (
        <p className="rounded-md border border-hairline bg-charcoal px-2 py-1.5 text-[11px] leading-relaxed text-sand">
          Mapped by <span className="text-linen">{nameUses(users)}</span>. Removing, renaming or retyping it asks first.
        </p>
      )}
      <NameInput name={field.name} taken={siblings.filter((_, at) => at !== index).map((other) => other.name)} onRename={(name) => onRename(path, name)} />
      <Prop label="Label" htmlFor="entity-field-label">
        <input id="entity-field-label" className={inputClass} value={field.label} placeholder="Shown to people"
          onChange={(event) => set('label', event.target.value, true)} />
      </Prop>
      <Prop label="Type" htmlFor="entity-field-type">
        <TypeSelect id="entity-field-type" value={field.type} onChange={(type) => onType(path, type)} />
      </Prop>
      {field.type === 'list' && (
        <Prop label="Each item is" htmlFor="entity-item-type" hint={field.items?.type === 'object' ? 'Add the item\'s sub-fields under the list.' : undefined}>
          <TypeSelect id="entity-item-type" value={field.items?.type ?? 'string'} exclude="list" onChange={(type) => onType(itemPath, type)} />
        </Prop>
      )}
      {field.type === 'entity' && (
        <LinkTargetSelect id="entity-field-target" value={field.entity_type} targets={linkTargets} onChange={(key) => set('entity_type', key)} />
      )}
      {field.type === 'list' && field.items?.type === 'entity' && (
        <LinkTargetSelect id="entity-item-target" value={field.items.entity_type} targets={linkTargets}
          onChange={(key) => onPatch(itemPath, { entity_type: key })} />
      )}
      {field.type === 'enum' && (
        <Prop label="Values" htmlFor="entity-field-enum" hint="One per line.">
          <ValuesInput id="entity-field-enum" values={field.enum} onChange={(values) => onPatch(path, { enum: values }, `${path.join('.')}.enum`)} />
        </Prop>
      )}
      {field.type === 'list' && field.items?.type === 'enum' && (
        <Prop label="Item values" htmlFor="entity-item-enum" hint="One per line.">
          <ValuesInput id="entity-item-enum" values={field.items.enum} onChange={(values) => onPatch(itemPath, { enum: values }, `${path.join('.')}.items.enum`)} />
        </Prop>
      )}
      <label className="flex items-center gap-2 text-[12px] text-linen">
        <input type="checkbox" className="h-3.5 w-3.5 accent-mineral-teal" checked={field.required}
          onChange={(event) => set('required', event.target.checked || undefined)} />
        Required
      </label>
      <Prop label="Classification" hint={CLASSIFICATION_INFO[field.classification].hint}>
        <div className="grid grid-cols-3 gap-1" role="group" aria-label="Classification">
          {CLASSIFICATIONS.map((value) => (
            <button key={value} type="button" aria-pressed={field.classification === value}
              onClick={() => set('classification', value === 'public' ? undefined : value)}
              className={`h-7 rounded-md border text-[11.5px] ${field.classification === value
                ? `${CLASSIFICATION_INFO[value].tone} bg-mocha-hover font-semibold` : 'border-hairline bg-charcoal text-sand hover:text-linen'}`}>
              {value}
            </button>
          ))}
        </div>
      </Prop>
      {field.type === 'string' && (
        <>
          <Prop label="Pattern" htmlFor="entity-field-pattern" hint="A regular expression, such as ^[A-Z]{2}$.">
            <input id="entity-field-pattern" className={`${inputClass} font-mono`} value={field.pattern ?? ''}
              onChange={(event) => set('pattern', event.target.value, true)} />
          </Prop>
          <div className="grid grid-cols-2 gap-2">
            <NumberInput id="entity-min-length" label="Shortest" value={field.min_length} onChange={(value) => set('min_length', value, true)} />
            <NumberInput id="entity-max-length" label="Longest" value={field.max_length} onChange={(value) => set('max_length', value, true)} />
          </div>
          <Prop label="Allowed values" htmlFor="entity-field-enum" hint="Optional, one per line.">
            <ValuesInput id="entity-field-enum" values={field.enum} onChange={(values) => onPatch(path, { enum: values }, `${path.join('.')}.enum`)} />
          </Prop>
        </>
      )}
      {(field.type === 'number' || field.type === 'integer') && (
        <div className="grid grid-cols-2 gap-2">
          <NumberInput id="entity-minimum" label="Minimum" value={field.minimum} onChange={(value) => set('minimum', value, true)} />
          <NumberInput id="entity-maximum" label="Maximum" value={field.maximum} onChange={(value) => set('maximum', value, true)} />
        </div>
      )}
      <Prop label="Description" htmlFor="entity-field-description">
        <textarea id="entity-field-description" rows={3} className={`${inputClass} h-auto resize-y py-1.5`} value={field.description}
          onChange={(event) => set('description', event.target.value, true)} />
      </Prop>
    </div>
  );
};
