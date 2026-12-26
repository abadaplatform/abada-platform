import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { Search } from 'lucide-react';
import { EngineAPI, EntitySummaryDTO } from '@/api/engine';
import { EntityChanges } from './EntityChanges';
import { EntityDetail } from './EntityDetail';
import { EntityLinksProvider } from './EntityLink';
import { formatWhen } from './entityFormat';

interface EntitiesPanelProps {
  projectId?: string;
  /** Opens the instance that sealed the entity. */
  onOpenInstance?: (instanceId: string) => void;
}

/**
 * The Business Entities of a project (ADR-004, B2): the entities its processes
 * sealed, each with its data, where every field came from, the instance that
 * produced it and an integrity check the engine recomputes. Nothing is edited
 * here: a change starts a process that proposes it to other people.
 */
export const EntitiesPanel: React.FC<EntitiesPanelProps> = ({ projectId, onOpenInstance }) => {
  const [entities, setEntities] = useState<EntitySummaryDTO[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [type, setType] = useState('ALL');
  const [search, setSearch] = useState('');
  const [selected, setSelected] = useState<EntitySummaryDTO | null>(null);

  useEffect(() => {
    if (!projectId) return;
    let live = true;
    setLoading(true);
    EngineAPI.getEntities(projectId)
      .then((found) => { if (live) { setEntities(found); setError(null); } })
      .catch((cause) => { if (live) setError(cause instanceof Error ? cause.message : 'Entities could not be loaded'); })
      .finally(() => { if (live) setLoading(false); });
    return () => { live = false; };
  }, [projectId]);

  /** Re-reads one entity after a change was opened on it. */
  const refresh = useCallback(async (id: string) => {
    if (!projectId) return;
    const found = await EngineAPI.getEntities(projectId);
    setEntities(found);
    setSelected((current) => (current?.id === id ? found.find((entity) => entity.id === id) ?? current : current));
  }, [projectId]);

  /** Follows a link to the entity itself, which the list may not hold (it reads the newest 100). */
  const openEntity = useCallback((id: string) => {
    if (!projectId) return;
    const listed = entities.find((entity) => entity.id === id);
    if (listed) setSelected(listed);
    else EngineAPI.getEntity(projectId, id).then(setSelected)
      .catch((cause) => setError(cause instanceof Error ? cause.message : 'The entity could not be loaded'));
  }, [projectId, entities]);

  const types = useMemo(() => [...new Set(entities.map((entity) => entity.typeKey))].sort(), [entities]);
  const shown = useMemo(() => {
    const needle = search.trim().toLowerCase();
    return entities.filter((entity) => (type === 'ALL' || entity.typeKey === type)
      && (!needle || entity.businessKey.toLowerCase().includes(needle)));
  }, [entities, type, search]);

  if (!projectId) return <p className="p-4 text-xs text-sand">Open a project to see its entities.</p>;

  return (
    <div className="flex h-full min-h-0 flex-col gap-3 p-4 text-linen">
      <div className="flex flex-wrap items-center gap-2">
        <label className="flex items-center gap-1.5 text-[11px] text-sand">
          Type
          <select aria-label="Entity type" value={type} onChange={(event) => setType(event.target.value)}
            className="rounded-control border border-hairline bg-charcoal px-2 py-1 text-xs text-linen">
            <option value="ALL">All types</option>
            {types.map((key) => <option key={key} value={key}>{key}</option>)}
          </select>
        </label>
        <label className="flex flex-1 items-center gap-1.5 rounded-control border border-hairline bg-charcoal px-2 py-1">
          <Search className="h-3.5 w-3.5 text-sand" aria-hidden="true" />
          <input aria-label="Search business keys" value={search} onChange={(event) => setSearch(event.target.value)}
            placeholder="Business key" className="w-full bg-transparent text-xs text-linen outline-none placeholder:text-sand" />
        </label>
      </div>
      {error && <p className="text-xs text-desert-rose">{error}</p>}

      <div className="grid min-h-0 flex-1 grid-cols-[minmax(200px,2fr)_3fr] gap-3">
        <ul aria-label="Entities" className="min-h-0 overflow-y-auto rounded-panel border border-hairline">
          {loading && <li className="p-3 text-xs text-sand">Loading…</li>}
          {!loading && shown.length === 0 && (
            <li className="p-3 text-xs text-sand">
              {entities.length === 0
                ? 'No sealed entity yet. A process with metadata.entity seals one when an instance completes; until then, see the Entity tab of the instance.'
                : 'No entity matches.'}
            </li>
          )}
          {shown.map((entity) => (
            <li key={entity.id}>
              <button type="button" onClick={() => setSelected(entity)} aria-current={selected?.id === entity.id ? 'true' : undefined}
                className={`flex w-full flex-col items-start gap-0.5 border-b border-hairline px-3 py-2 text-left transition-colors hover:bg-mocha ${
                  selected?.id === entity.id ? 'bg-mocha' : ''}`}>
                <span className="font-mono text-xs text-linen">{entity.businessKey}</span>
                <span className="text-[11px] text-sand">
                  {entity.typeKey} · v{entity.headVersion} · {entity.status.toLowerCase()}
                  {entity.openChangeRequestId ? ' · change in progress' : ''} · {formatWhen(entity.updatedAt)}
                </span>
              </button>
            </li>
          ))}
        </ul>

        <section aria-label="Entity" className="min-h-0 overflow-y-auto rounded-panel border border-hairline p-3">
          {!selected && <p className="text-xs text-sand">Select an entity to see its data and where it came from.</p>}
          {selected && (
            <EntityLinksProvider projectId={projectId} onOpenEntity={openEntity}>
              <EntityDetail key={selected.id} projectId={projectId} entity={selected} onOpenInstance={onOpenInstance}>
                <EntityChanges projectId={projectId} entity={selected}
                  onOpenInstance={onOpenInstance} onChanged={() => void refresh(selected.id)} />
              </EntityDetail>
            </EntityLinksProvider>
          )}
        </section>
      </div>
    </div>
  );
};
