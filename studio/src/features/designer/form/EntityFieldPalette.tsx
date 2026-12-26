import React from 'react';
import { Check } from 'lucide-react';
import type { FormSchema } from '@/features/inbox/formSchema';
import type { EntityTypeModel } from '@/lib/entity/entityTypeModel';
import { linkableTypes } from '@/lib/forms/entityLink';
import { CLASSIFICATION_INFO, paletteOf } from '../entity/fieldTypes';
import { inputClass } from '../DesignerControls';
import { DRAG_ENTITY } from './projectEntityTypes';

interface EntityFieldPaletteProps {
  types: EntityTypeModel[] | null;
  failed: boolean;
  schema: FormSchema;
  onType: (key: string | undefined) => void;
  onAdd: (name: string) => void;
  /** Shows the form field that already fills an entity field. */
  onSelect: (fieldId: string) => void;
}

/**
 * The entity type a form fills, and its fields to drag onto the form. Linking
 * is optional: a form without a type, and fields outside the entity such as a
 * comment, work as they always did.
 */
export const EntityFieldPalette: React.FC<EntityFieldPaletteProps> = ({ types, failed, schema, onType, onAdd, onSelect }) => {
  const type = types?.find((candidate) => candidate.key === schema.entityType);
  return (
    <div className="mb-3 border-b border-hairline pb-3">
      <label htmlFor="form-entity-type" className="mb-1.5 block text-[10.5px] font-semibold uppercase tracking-wider text-moss">Entity</label>
      {failed ? <p className="text-[11px] leading-relaxed text-saffron">The entity types could not be loaded. Close and open the form to try again.</p>
        : types && types.length === 0 && !schema.entityType ? (
          <p className="text-[11px] leading-relaxed text-sand-dim">This project has no entity type yet. Create one under resources/ to drag its fields here.</p>
        ) : (
          <select id="form-entity-type" className={inputClass} value={schema.entityType ?? ''} disabled={!types}
            onChange={(event) => onType(event.target.value || undefined)}>
            <option value="">{types ? 'Not linked' : 'Loading…'}</option>
            {schema.entityType && !type && <option value={schema.entityType}>{schema.entityType}{types ? ' (missing)' : ''}</option>}
            {types?.map((candidate) => <option key={candidate.key} value={candidate.key}>{candidate.name || candidate.key}</option>)}
          </select>
        )}
      {type && (
        <ul className="mt-1.5 grid gap-1" aria-label={`Fields of ${type.name || type.key}`}>
          {type.fields.map((field) => {
            const filledBy = schema.fields.find((candidate) => candidate.entityField === field.name);
            const possible = linkableTypes(field).length > 0;
            const label = field.label || field.name;
            return (
              <li key={field.name}>
                <button type="button" draggable={possible && !filledBy} aria-disabled={!possible}
                  title={!possible ? field.type === 'entity' || field.items?.type === 'entity'
                    ? 'Links to another entity: map it to the variable of a step that attaches or creates one'
                    : `No form field can hold a ${field.type === 'list' ? 'list of this kind' : field.type}; fill it from the process`
                    : filledBy ? `Filled by '${filledBy.label || filledBy.id}'` : `Add ${label}`}
                  onClick={() => (filledBy ? onSelect(filledBy.id) : possible && onAdd(field.name))}
                  onDragStart={(event) => {
                    event.dataTransfer.setData(DRAG_ENTITY, field.name);
                    event.dataTransfer.effectAllowed = 'copy';
                  }}
                  className={`flex h-7 w-full items-center gap-1.5 rounded-md border px-2 text-left text-[12px] ${!possible
                    ? 'cursor-not-allowed border-hairline bg-charcoal opacity-45' : filledBy ? 'border-transparent text-sand hover:text-linen'
                      : 'cursor-grab border-amethyst/40 bg-charcoal text-linen-muted hover:border-amethyst hover:text-linen'}`}>
                  <span className="w-4 shrink-0 text-center font-mono text-[10.5px] text-sand">{paletteOf(field.type).glyph}</span>
                  <span className="truncate">{label}</span>
                  {field.required && <span className="text-desert-rose" title="Required by the entity">*</span>}
                  <span className="ml-auto flex shrink-0 items-center gap-1">
                    {field.classification === 'pii' && (
                      <span className={`rounded border px-1 text-[9.5px] ${CLASSIFICATION_INFO.pii.tone}`} title={CLASSIFICATION_INFO.pii.hint}>pii</span>
                    )}
                    {filledBy && <Check className="h-3 w-3 text-sage-green" aria-label="On the form" />}
                  </span>
                </button>
              </li>
            );
          })}
        </ul>
      )}
    </div>
  );
};
