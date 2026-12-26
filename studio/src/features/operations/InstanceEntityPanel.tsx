import React from 'react';
import { InstanceEntityDTO, DraftEntityFieldDTO } from '@/api/engine';
import { EntityDetail } from './EntityDetail';
import { EntityStateBadge } from './EntityStateBadge';
import { EntityValue } from './EntityValue';
import { ENTITY_STATES } from './entityStates';

const Note: React.FC<{ children: React.ReactNode }> = ({ children }) => (
  <p className="rounded-panel border border-dashed border-hairline p-3 text-xs leading-relaxed text-sand">{children}</p>
);

const FieldValue: React.FC<{ field: DraftEntityFieldDTO }> = ({ field }) => {
  if (field.state === 'WAITING') {
    return (
      <span className="font-sans text-sand" title={field.problem ?? undefined}>
        {field.blocking ? 'Waiting for a value' : 'No value (optional)'}
      </span>
    );
  }
  return (
    <>
      <EntityValue value={field.value} hiddenLabel="hidden" />
      {field.state === 'INVALID' && (
        <span className="mt-0.5 block font-sans text-[11px] text-desert-rose">{field.problem}</span>
      )}
    </>
  );
};

/**
 * The Business Entity of the instance on screen: the draft filling in while
 * the process runs, then the same entity sealed.
 */
export const InstanceEntityPanel: React.FC<{
  projectId?: string;
  entity: InstanceEntityDTO | null;
  error?: string | null;
  className?: string;
}> = ({ projectId, entity, error, className = '' }) => {
  if (!projectId) return null;
  if (!entity) {
    return <p className={`text-xs ${error ? 'text-desert-rose' : 'text-sand'} ${className}`}>{error ?? 'Loading…'}</p>;
  }
  if (entity.state === 'SEALED' && entity.entity) {
    return (
      <div className={className}>
        <EntityDetail key={entity.entity.id} projectId={projectId} entity={entity.entity} />
      </div>
    );
  }
  if (entity.state === 'NONE') {
    return (
      <div className={className}>
        <Note>
          This process does not create an entity. To get one, add an <code>entity</code> block to the process
          metadata, deploy it and start a new instance.
        </Note>
      </div>
    );
  }
  if (entity.state === 'NOT_CREATED') {
    return (
      <div className={className}>
        <Note>
          No <span className="font-mono text-linen">{entity.typeKey}</span> entity was created: only an instance that
          completes seals one, and this one ended before that.
        </Note>
      </div>
    );
  }
  const ready = entity.fields.filter((field) => field.state === 'READY').length;
  const invalid = entity.fields.filter((field) => field.state === 'INVALID').length;
  return (
    <section aria-label="Draft entity" className={`flex flex-col gap-3 text-linen ${className}`}>
      <header>
        <div className="flex flex-wrap items-center gap-2">
          <h3 className="font-mono text-sm font-semibold text-linen">{entity.typeKey}</h3>
          <EntityStateBadge state="DRAFT" />
          <span className="ml-auto text-[11px] tabular-nums text-sand">{ready} of {entity.fields.length} fields ready</span>
        </div>
        <p className="mt-1 text-[11px] text-sand">{ENTITY_STATES.DRAFT.hint}</p>
        {entity.businessKey && (
          <p className="mt-1 text-[11px] text-sand">
            Future key: <span className="font-mono text-linen">{entity.businessKey}</span>
            {entity.businessKey.includes('#') ? ' (numbered when sealed)' : ''}
          </p>
        )}
      </header>
      {invalid > 0 && (
        <p role="status" className="rounded-control border border-desert-rose/50 px-3 py-2 text-xs text-desert-rose">
          {invalid === 1 ? 'One value does' : `${invalid} values do`} not match the entity type. The process cannot
          end until {invalid === 1 ? 'it is' : 'they are'} corrected.
        </p>
      )}
      <table className="w-full text-xs">
        <thead>
          <tr className="text-left text-[11px] text-sand">
            <th className="py-1 pr-2 font-medium">Field</th>
            <th className="py-1 pr-2 font-medium">Value now</th>
            <th className="py-1 font-medium">Comes from</th>
          </tr>
        </thead>
        <tbody>
          {entity.fields.map((field) => (
            <tr key={field.name} className="border-t border-hairline align-top">
              <td className="py-1.5 pr-2 font-mono text-linen" title={field.label ?? undefined}>{field.name}</td>
              <td className="max-w-[260px] break-words py-1.5 pr-2 font-mono"><FieldValue field={field} /></td>
              <td className="py-1.5 font-mono text-[11px] text-sand">{field.expression}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </section>
  );
};
