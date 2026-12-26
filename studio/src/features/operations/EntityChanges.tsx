import React, { useEffect, useState } from 'react';
import { ChevronDown, ChevronRight, PenLine } from 'lucide-react';
import { ChangeProcessDTO, EngineAPI, EntityChangeDTO, EntityChangeSummaryDTO, EntitySummaryDTO } from '@/api/engine';
import { EntityChangeCard } from './EntityChangeCard';
import { formatWhen } from './entityFormat';
import { CHANGE_STATES } from './entityStates';

const message = (cause: unknown, fallback: string) => (cause instanceof Error ? cause.message : fallback);

/**
 * How an entity changes: the processes that may change it, and every change
 * asked so far. Mount it with the entity id in its `key`.
 */
export const EntityChanges: React.FC<{
  projectId: string;
  entity: Pick<EntitySummaryDTO, 'id' | 'headVersion' | 'openChangeRequestId' | 'status'>;
  onOpenInstance?: (instanceId: string) => void;
  /** Called once a change process has started on the entity. */
  onChanged?: () => void;
}> = ({ projectId, entity, onOpenInstance, onChanged }) => {
  const [changes, setChanges] = useState<EntityChangeSummaryDTO[] | null>(null);
  const [processes, setProcesses] = useState<ChangeProcessDTO[]>([]);
  const [choosing, setChoosing] = useState(false);
  const [starting, setStarting] = useState(false);
  const [started, setStarted] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [shown, setShown] = useState<string | null>(null);

  useEffect(() => {
    let live = true;
    Promise.all([EngineAPI.getEntityChanges(projectId, entity.id), EngineAPI.getChangeProcesses(projectId, entity.id)])
      .then(([found, options]) => { if (live) { setChanges(found); setProcesses(options); setError(null); } })
      .catch((cause) => { if (live) setError(message(cause, 'The changes could not be loaded')); });
    return () => { live = false; };
  }, [projectId, entity.id, entity.headVersion, entity.openChangeRequestId]);

  const start = async (process: ChangeProcessDTO) => {
    setStarting(true);
    try {
      const { processInstanceId } = await EngineAPI.openEntityChange(projectId, entity.id, process.key);
      setChoosing(false);
      setStarted(processInstanceId);
      setError(null);
      onChanged?.();
    } catch (cause) {
      setError(message(cause, 'The change could not start'));
    } finally {
      setStarting(false);
    }
  };

  const running = entity.openChangeRequestId
    ? changes?.find((change) => change.id === entity.openChangeRequestId) : undefined;
  const available = entity.status === 'ACTIVE' && processes.length > 0;

  return (
    <section aria-label="Changes" className="flex flex-col gap-2 text-xs text-linen">
      <div className="flex flex-wrap items-center gap-2">
        <h3 className="text-[11px] font-semibold uppercase tracking-wider text-sand">Changes</h3>
        {available && !entity.openChangeRequestId && (
          <button type="button" aria-expanded={choosing} onClick={() => setChoosing(!choosing)}
            className="ml-auto flex items-center gap-1 rounded-control border border-mineral-teal/50 px-2 py-1 text-[11px] text-linen hover:bg-mineral-teal/15">
            <PenLine className="h-3 w-3" aria-hidden="true" /> Propose a change
          </button>
        )}
      </div>
      {error && <p role="alert" className="text-desert-rose">{error}</p>}

      {choosing && (
        <div className="rounded-panel border border-hairline p-3">
          <p className="text-[11px] text-sand">
            Choose the process that carries the change. The entity stays as it is until the change is approved.
          </p>
          <ul className="mt-2 flex flex-col gap-1.5">
            {processes.map((process) => (
              <li key={process.key}>
                <button type="button" disabled={starting} onClick={() => void start(process)}
                  className="w-full rounded-control border border-hairline px-3 py-2 text-left hover:border-hairline-strong hover:bg-mocha disabled:opacity-50">
                  <span className="block font-semibold">{process.name}</span>
                  <span className="block text-[11px] text-sand">Can change: {process.fields.join(', ')}</span>
                </button>
              </li>
            ))}
          </ul>
        </div>
      )}
      {started && (
        <p role="status" className="text-mineral-teal-bright">
          The change process started. Its first task is in the inbox of the people it is assigned to.
          {onOpenInstance && (
            <> <button type="button" className="underline" onClick={() => onOpenInstance(started)}>Open the instance</button></>
          )}
        </p>
      )}
      {!started && running && (
        <p className="text-saffron">
          {running.requestedBy} is changing this entity. Another change can start when this one ends.
        </p>
      )}
      {changes?.length === 0 && !started && (
        <p className="text-sand">
          {processes.length === 0
            ? 'No deployed process can change this entity. List one under change.processes in its type, then deploy it.'
            : 'No change was asked yet.'}
        </p>
      )}
      <ul className="flex flex-col">
        {changes?.map((change) => (
          <ChangeRow key={change.id} projectId={projectId} entityId={entity.id} summary={change}
            open={shown === change.id} onToggle={() => setShown(shown === change.id ? null : change.id)}
            onOpenInstance={onOpenInstance} />
        ))}
      </ul>
    </section>
  );
};

const ChangeRow: React.FC<{
  projectId: string;
  entityId: string;
  summary: EntityChangeSummaryDTO;
  open: boolean;
  onToggle: () => void;
  onOpenInstance?: (instanceId: string) => void;
}> = ({ projectId, entityId, summary, open, onToggle, onOpenInstance }) => {
  const [change, setChange] = useState<EntityChangeDTO | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    let live = true;
    EngineAPI.getEntityChange(projectId, entityId, summary.id)
      .then((found) => { if (live) { setChange(found); setError(null); } })
      .catch((cause) => { if (live) setError(message(cause, 'The change could not be loaded')); });
    return () => { live = false; };
  }, [open, projectId, entityId, summary.id, summary.status]);

  const state = CHANGE_STATES[summary.status];
  const Chevron = open ? ChevronDown : ChevronRight;
  return (
    <li className="border-t border-hairline first:border-t-0">
      <button type="button" aria-expanded={open} onClick={onToggle}
        className="flex w-full items-center gap-2 py-2 text-left hover:bg-mocha">
        <Chevron className="h-3 w-3 shrink-0 text-sand" aria-hidden="true" />
        <span className={`shrink-0 rounded-full border px-2 py-0.5 text-[10px] font-semibold ${state.tone}`}>
          {state.label}{summary.committedVersion ? ` · v${summary.committedVersion}` : ''}
        </span>
        <span className="min-w-0 flex-1 truncate">{summary.reason ?? <span className="text-sand">No reason given yet</span>}</span>
        <span className="shrink-0 text-[11px] text-sand">{summary.requestedBy} · {formatWhen(summary.openedAt)}</span>
      </button>
      {open && (
        <div className="mb-2 rounded-panel border border-hairline p-3">
          {error && <p className="text-desert-rose">{error}</p>}
          {!change && !error && <p className="text-sand">Loading…</p>}
          {change && <EntityChangeCard change={change} />}
          {onOpenInstance && (
            <button type="button" onClick={() => onOpenInstance(summary.instanceId)}
              className="mt-3 text-[11px] text-sand underline hover:text-linen">
              Open the instance of {summary.processKey}
            </button>
          )}
        </div>
      )}
    </li>
  );
};
