import React from 'react';
import { Lock } from 'lucide-react';
import { JsonValueInline } from '@/components/json/JsonInline';
import { EntityLink } from './EntityLink';
import { isEntityLink, isHiddenPii, isLinkList } from './entityFormat';

/** A field value of an entity: links to other entities open in place, and personal data the caller may not read is a badge. */
export const EntityValue: React.FC<{ value: unknown; hiddenLabel?: string }> = ({ value, hiddenLabel = 'encrypted' }) => {
  if (isHiddenPii(value)) {
    return (
      <span title="Personal data. Operators, maintainers and owners of the project can read it."
        className="inline-flex items-center gap-1 rounded-full border border-dashed border-hairline-strong px-1.5 font-sans text-[10px] font-semibold uppercase tracking-wider text-sand">
        <Lock className="h-2.5 w-2.5" aria-hidden="true" /> {hiddenLabel}
      </span>
    );
  }
  if (isEntityLink(value)) return <EntityLink link={value} />;
  if (isLinkList(value)) {
    return <span className="block">{value.map((link) => <EntityLink key={link.id} link={link} />)}</span>;
  }
  return <JsonValueInline value={value} />;
};
