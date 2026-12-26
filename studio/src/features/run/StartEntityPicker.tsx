import React, { useEffect, useState } from 'react';
import { EngineAPI, EntitySummaryDTO } from '@/api/engine';

/** Picks the sealed entity a new instance starts on, by its business key. */
export const StartEntityPicker: React.FC<{
  projectId?: string;
  typeKey: string;
  value: string;
  onChange: (businessKey: string) => void;
  disabled?: boolean;
}> = ({ projectId, typeKey, value, onChange, disabled }) => {
  const [entities, setEntities] = useState<EntitySummaryDTO[] | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!projectId) return;
    let live = true;
    EngineAPI.getEntities(projectId, { type: typeKey })
      .then((found) => { if (live) { setEntities(found.filter((entity) => entity.status !== 'ERASED')); setError(null); } })
      .catch((cause) => { if (live) setError(cause instanceof Error ? cause.message : 'Entities could not be loaded'); });
    return () => { live = false; };
  }, [projectId, typeKey]);

  const chosen = entities?.find((entity) => entity.businessKey === value);
  return (
    <div className="rounded-xl border border-hairline bg-charcoal p-3">
      <label className="block text-[11px] font-semibold text-linen">
        Entity to attach <span className="font-mono font-normal text-sand">{typeKey}</span>
        {/* Typed or picked: the list holds only the 100 most recent entities. */}
        <input aria-label="Entity to attach" list="start-entities" value={value} disabled={disabled}
          placeholder="Business key" onChange={(event) => onChange(event.target.value)}
          className="mt-1.5 w-full rounded-control border border-hairline bg-mocha px-2 py-1.5 font-mono text-xs font-normal text-linen outline-none focus:border-mineral-teal disabled:opacity-60" />
      </label>
      <datalist id="start-entities">
        {entities?.map((entity) => <option key={entity.id} value={entity.businessKey}>version {entity.headVersion}</option>)}
      </datalist>
      <p className={`mt-1.5 text-[11px] ${error ? 'text-desert-rose' : 'text-sand'}`}>
        {error
          ?? (entities?.length === 0 ? `No ${typeKey} entity is sealed in this project yet.`
            : chosen ? `The instance reads version ${chosen.headVersion} and keeps it, even if the entity changes later.`
              : 'The instance reads the current version and keeps it, even if the entity changes later.')}
      </p>
    </div>
  );
};
