import React, { useState } from 'react';
import { AttachedEntityDTO, InstanceEntityDTO, DraftEntityFieldDTO } from '@/api/engine';
import { WorkflowNode } from '@/types';
import { EntityChangeCard } from './EntityChangeCard';
import { EntityDetail } from './EntityDetail';
import { EntityLinksProvider } from './EntityLink';
import { EntityStateBadge } from './EntityStateBadge';
import { EntityValue } from './EntityValue';
import { formatWhen } from './entityFormat';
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

/** One entity the instance read or created at a step, with its data at that version. */
const AttachedEntity: React.FC<{ projectId: string; attached: AttachedEntityDTO; created?: boolean }> = ({ projectId, attached, created }) => {
  const [open, setOpen] = useState(false);
  return (
    <li className="rounded-panel border border-hairline p-3">
      <div className="flex flex-wrap items-center gap-2">
        <span className="font-mono text-sm font-semibold text-linen">{attached.businessKey}</span>
        <span className="font-mono text-[11px] text-sand">{attached.typeKey}</span>
        <span className="rounded-control border border-mineral-teal/40 px-1.5 py-0.5 text-[11px] text-mineral-teal-bright">
          Version {attached.version}
        </span>
        <button type="button" aria-expanded={open} onClick={() => setOpen(!open)}
          className="ml-auto rounded-control border border-hairline px-2 py-1 text-[11px] text-sand hover:border-hairline-strong hover:text-linen">
          {open ? 'Hide data' : 'Show data'}
        </button>
      </div>
      <p className="mt-1 text-[11px] text-sand">
        {attached.activityId
          ? <>{created ? 'Created' : 'Read'} by step <span className="font-mono text-linen">{attached.activityId}</span></>
          : 'Attached when the instance started'}
        {` · ${formatWhen(attached.attachedAt)}`}
      </p>
      {attached.headVersion > attached.version && (
        <p className="mt-1 text-[11px] text-saffron">
          The entity is now at version {attached.headVersion}. {created ? 'This instance created' : 'This instance keeps'} version {attached.version}.
        </p>
      )}
      {open && (
        <div className="mt-3 border-t border-hairline pt-3">
          <EntityDetail projectId={projectId} version={attached.version} entity={{ id: attached.entityId,
            typeKey: attached.typeKey, businessKey: attached.businessKey, headVersion: attached.headVersion }} />
        </div>
      )}
    </li>
  );
};

/** The steps of the process that create or read an entity and that the instance has not run yet. */
const stepsAhead = (nodes: WorkflowNode[], entity: InstanceEntityDTO) => {
  const done = new Set([...(entity.created ?? []), ...entity.attached].map((made) => made.activityId));
  return nodes.flatMap((node) => {
    if (done.has(node.id)) return [];
    if (node.entityCreateConfig) return [{ id: node.id, title: node.title, typeKey: node.entityCreateConfig.entityType, creates: true }];
    if (node.entityAttachConfig) return [{ id: node.id, title: node.title, typeKey: node.entityAttachConfig.entityType, creates: false }];
    return [];
  });
};

/**
 * The Business Entities of the instance on screen: the one it creates (a draft
 * while the process runs, then sealed), the one it changes, and the ones it only
 * reads, each pinned to the version it read.
 */
export const InstanceEntityPanel: React.FC<{
  projectId?: string;
  entity: InstanceEntityDTO | null;
  error?: string | null;
  className?: string;
  /** The steps of the instance's own process version, to announce the entities still to come. */
  nodes?: WorkflowNode[];
  /** The instance has ended: the steps it did not run will not run. */
  ended?: boolean;
}> = ({ projectId, entity, error, className = '', nodes = [], ended = false }) => {
  if (!projectId) return null;
  if (!entity) {
    return <p className={`text-xs ${error ? 'text-desert-rose' : 'text-sand'} ${className}`}>{error ?? 'Loading…'}</p>;
  }
  const created = entity.created ?? [];
  const ahead = stepsAhead(nodes, entity);
  const nothing = entity.attached.length + created.length + ahead.length === 0;
  return (
    <EntityLinksProvider projectId={projectId}>
    <div className={`flex flex-col gap-4 ${className}`}>
      {(entity.state !== 'NONE' || nothing) && <CreatedEntity projectId={projectId} entity={entity} />}
      {entity.change && (
        <section aria-label="Entity change">
          <EntityChangeCard change={entity.change} />
        </section>
      )}
      {created.length > 0 && (
        <section aria-label="Entities created on the way">
          <h3 className="text-[11px] font-semibold uppercase tracking-wider text-sand">Created on the way</h3>
          <ul className="mt-2 flex flex-col gap-2">
            {created.map((made) => <AttachedEntity key={made.entityId} projectId={projectId} attached={made} created />)}
          </ul>
        </section>
      )}
      {ahead.length > 0 && (
        <section aria-label="Entity steps not reached">
          <h3 className="text-[11px] font-semibold uppercase tracking-wider text-sand">{ended ? 'Steps not reached' : 'Steps to come'}</h3>
          <p className="mt-1 text-[11px] text-sand">
            {ended ? 'The instance ended without running these steps.' : 'If the instance reaches these steps, their entities show here.'}
          </p>
          <ul className="mt-2 flex flex-col gap-2">
            {ahead.map((step) => (
              <li key={step.id} className="rounded-panel border border-dashed border-hairline p-3 text-[11px] text-sand">
                {step.creates ? 'Creates' : 'Reads'} <span className="font-mono text-linen">{step.typeKey}</span> at
                step <span className="text-linen">{step.title}</span>
              </li>
            ))}
          </ul>
        </section>
      )}
      {entity.attached.length > 0 && (
        <section aria-label="Attached entities">
          <h3 className="text-[11px] font-semibold uppercase tracking-wider text-sand">{entity.change ? 'Version it started from' : 'Attached, read only'}</h3>
          <ul className="mt-2 flex flex-col gap-2">
            {entity.attached.map((attached, index) => (
              <AttachedEntity key={`${attached.entityId}-${index}`} projectId={projectId} attached={attached} />
            ))}
          </ul>
        </section>
      )}
    </div>
    </EntityLinksProvider>
  );
};

/** The entity the instance creates: the draft filling in, then the same entity sealed. */
const CreatedEntity: React.FC<{ projectId: string; entity: InstanceEntityDTO }> = ({ projectId, entity }) => {
  if (entity.state === 'SEALED' && entity.entity) {
    return (
      <>
        <EntityDetail key={entity.entity.id} projectId={projectId} entity={entity.entity} />
      </>
    );
  }
  if (entity.state === 'NONE') {
    return (
      <>
        <Note>
          This process does not create or read an entity. To create one, add an <code>entity</code> block to the process
          metadata, deploy it and start a new instance.
        </Note>
      </>
    );
  }
  if (entity.state === 'NOT_CREATED') {
    return (
      <>
        <Note>
          No <span className="font-mono text-linen">{entity.typeKey}</span> entity was created: only an instance that
          completes seals one, and this one ended before that.
        </Note>
      </>
    );
  }
  const ready = entity.fields.filter((field) => field.state === 'READY').length;
  const invalid = entity.fields.filter((field) => field.state === 'INVALID').length;
  return (
    <section aria-label="Draft entity" className="flex flex-col gap-3 text-linen">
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
