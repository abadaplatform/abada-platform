import React from 'react';
import { PenLine, ShieldCheck } from 'lucide-react';
import { ENTITY_STATES, EntityLifeState } from './entityStates';

/** Draft or Sealed, with what it means on hover. */
export const EntityStateBadge: React.FC<{ state: EntityLifeState }> = ({ state }) => {
  const Icon = state === 'SEALED' ? ShieldCheck : PenLine;
  return (
    <span title={ENTITY_STATES[state].hint}
      className={`inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-[10px] font-semibold ${state === 'SEALED'
        ? 'border-mineral-teal/40 text-mineral-teal-bright' : 'border-dashed border-saffron/50 text-saffron'}`}>
      <Icon className="h-2.5 w-2.5" aria-hidden="true" /> {ENTITY_STATES[state].label}
    </span>
  );
};
