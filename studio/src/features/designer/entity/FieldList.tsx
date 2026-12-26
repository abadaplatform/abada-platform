import React, { useState } from 'react';
import { AlertCircle, GripVertical, Link2, Plus } from 'lucide-react';
import type { AplValidationIssue } from '@/api/apl';
import { type EntityField, type EntityFieldType, type EntityTypeModel, type NodePath, fieldsAt } from '@/lib/entity/entityTypeModel';
import { type EntityTypeUse, nameUses, usesOfField } from '@/lib/entity/entityTypeUsage';
import { CLASSIFICATION_INFO, issueField, paletteOf, samePath } from './fieldTypes';

export const DRAG_NEW_FIELD = 'application/x-abada-entity-new';
const DRAG_MOVE_FIELD = 'application/x-abada-entity-move';

interface FieldListProps {
  model: EntityTypeModel;
  selection: NodePath | null;
  issues: AplValidationIssue[];
  uses: EntityTypeUse[];
  onSelect: (path: NodePath) => void;
  onAdd: (type: EntityFieldType, listPath: NodePath, index?: number) => void;
  /** `to` is the field's index once moved. */
  onMove: (path: NodePath, to: number) => void;
  onNotice: (message: string) => void;
}

/** Where the sub-fields of a field live, or null when it has none to show. */
const childList = (field: EntityField, path: NodePath): NodePath | null => (
  field.type === 'object' ? [...path, 'fields']
    : field.type === 'list' && field.items?.type === 'object' ? [...path, 'items', 'fields'] : null);

const typeText = (field: EntityField): string => (field.type === 'list' ? `list of ${field.items?.type ?? '?'}` : field.type);

/** The fields of the type, one row each; sub-fields sit under their object. Rows are reordered by dragging. */
export const FieldList: React.FC<FieldListProps> = ({ model, selection, issues, uses, onSelect, onAdd, onMove, onNotice }) => {
  const [drop, setDrop] = useState<string | null>(null);
  const faulty = new Set(issues.map((issue) => issueField(issue)?.join('.')).filter(Boolean));

  const accepts = (event: React.DragEvent) =>
    event.dataTransfer.types.includes(DRAG_NEW_FIELD) || event.dataTransfer.types.includes(DRAG_MOVE_FIELD);

  const dropAt = (event: React.DragEvent, listPath: NodePath, index: number) => {
    event.preventDefault();
    event.stopPropagation();
    setDrop(null);
    const type = event.dataTransfer.getData(DRAG_NEW_FIELD) as EntityFieldType;
    if (type) {
      onAdd(type, listPath, index);
      return;
    }
    const moved = event.dataTransfer.getData(DRAG_MOVE_FIELD);
    if (!moved) return;
    const path = JSON.parse(moved) as NodePath;
    if (!samePath(path.slice(0, -1), listPath)) {
      onNotice('A field can be reordered next to its neighbours, not moved into another object.');
      return;
    }
    const from = Number(path[path.length - 1]);
    onMove(path, from < index ? index - 1 : index);
  };

  const rows = (listPath: NodePath, depth: number): React.ReactNode => {
    const fields = fieldsAt(model, listPath);
    const slot = (index: number) => `${listPath.join('.')}:${index}`;
    return (
      <>
        {fields.map((field, index) => {
          const path = [...listPath, index];
          const selected = samePath(selection, path);
          const children = childList(field, path);
          const users = depth === 0 ? usesOfField(uses, field.name) : [];
          const info = CLASSIFICATION_INFO[field.classification];
          const indexAt = (event: React.DragEvent) => {
            const box = event.currentTarget.getBoundingClientRect();
            return event.clientY > box.top + box.height / 2 ? index + 1 : index;
          };
          return (
            <div key={index} role="listitem">
              <div role="button" tabIndex={0} draggable data-entity-field={path.join('.')} aria-pressed={selected}
                aria-label={`${field.name || 'unnamed field'}, ${typeText(field)}${field.required ? ', required' : ''}, ${field.classification}`}
                onClick={() => onSelect(path)}
                onFocus={() => { if (!selected) onSelect(path); }}
                onKeyDown={(event) => { if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); onSelect(path); } }}
                onDragStart={(event) => {
                  event.dataTransfer.setData(DRAG_MOVE_FIELD, JSON.stringify(path));
                  event.dataTransfer.effectAllowed = 'move';
                }}
                onDragOver={(event) => {
                  if (!accepts(event)) return;
                  event.preventDefault();
                  setDrop(slot(indexAt(event)));
                }}
                onDragLeave={() => setDrop(null)}
                onDrop={(event) => dropAt(event, listPath, indexAt(event))}
                style={{ marginLeft: depth * 22 }}
                className={`relative flex min-h-[34px] cursor-pointer items-center gap-2 rounded-md border bg-mocha px-2 py-1 focus:outline-none ${selected
                  ? 'border-mineral-teal ring-1 ring-inset ring-mineral-teal' : 'border-hairline hover:border-hairline-strong'}`}>
                {drop === slot(index) && <span className="absolute inset-x-0 -top-[4px] h-0.5 rounded bg-mineral-teal" />}
                {drop === slot(index + 1) && index === fields.length - 1 && <span className="absolute inset-x-0 -bottom-[4px] h-0.5 rounded bg-mineral-teal" />}
                <GripVertical className="h-3.5 w-3.5 shrink-0 cursor-grab text-sand-dim" aria-hidden="true" />
                <span className="w-5 shrink-0 text-center font-mono text-[10.5px] text-sand" aria-hidden="true">{paletteOf(field.type).glyph}</span>
                <span className="min-w-0 flex-1 truncate">
                  <span className="font-mono text-[12.5px] text-linen">{field.name || <em className="text-sand-dim">unnamed</em>}</span>
                  {field.required && <span className="text-desert-rose" title="Required"> *</span>}
                  {field.label && <span className="ml-2 text-[11.5px] text-sand">{field.label}</span>}
                </span>
                {faulty.has(path.join('.')) && <AlertCircle className="h-3.5 w-3.5 shrink-0 text-desert-rose" aria-label="Has a problem" />}
                {users.length > 0 && (
                  <span title={`Mapped by ${nameUses(users)}`} className="shrink-0 text-sand"><Link2 className="h-3 w-3" aria-label={`Mapped by ${nameUses(users)}`} /></span>
                )}
                <span className="hidden shrink-0 text-[11px] text-sand sm:inline">{typeText(field)}</span>
                <span className={`w-[62px] shrink-0 rounded border px-1 text-center text-[10.5px] ${info.tone}`}>{info.label}</span>
              </div>
              {children && (
                <div role="list" aria-label={`Fields of ${field.name}`} className="mt-1.5 grid gap-1.5">
                  {rows(children, depth + 1)}
                </div>
              )}
            </div>
          );
        })}
        <button type="button" onClick={() => onAdd('string', listPath)}
          onDragOver={(event) => { if (accepts(event)) { event.preventDefault(); setDrop(slot(-1)); } }}
          onDragLeave={() => setDrop(null)}
          onDrop={(event) => dropAt(event, listPath, fields.length)}
          style={{ marginLeft: depth * 22 }}
          className={`flex h-7 items-center justify-center gap-1.5 rounded-md border border-dashed text-[11.5px] ${drop === slot(-1)
            ? 'border-mineral-teal bg-mineral-teal/10 text-mineral-teal-bright' : 'border-hairline text-sand hover:text-linen'}`}>
          <Plus className="h-3 w-3" /> {depth === 0 ? 'Add a field, or drop one here' : 'Add a sub-field'}
        </button>
      </>
    );
  };

  return <div role="list" aria-label="Fields" className="grid gap-1.5">{rows(['fields'], 0)}</div>;
};
