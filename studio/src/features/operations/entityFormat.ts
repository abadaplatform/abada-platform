/** Key of the object that replaces a pii value the caller may not read (engine: EntityReader.PII_MARKER). */
const PII_MARKER = '$pii';

export const isHiddenPii = (value: unknown) =>
  typeof value === 'object' && value !== null && !Array.isArray(value)
  && Object.keys(value).length === 1 && PII_MARKER in value;

/** A link one entity holds to a signed version of another (engine: EntityLinks). */
export interface EntityLinkValue { id: string; type: string; key: string; version: number; chain_sha256: string }

export const isEntityLink = (value: unknown): value is EntityLinkValue => {
  if (typeof value !== 'object' || value === null) return false;
  const link = value as Partial<EntityLinkValue>;
  return typeof link.id === 'string' && typeof link.type === 'string' && typeof link.key === 'string'
    && typeof link.version === 'number' && typeof link.chain_sha256 === 'string';
};

export const isLinkList = (value: unknown): value is EntityLinkValue[] =>
  Array.isArray(value) && value.length > 0 && value.every(isEntityLink);

export interface LinkListChange {
  added: EntityLinkValue[];
  removed: EntityLinkValue[];
  /** Still linked, at another version. */
  moved: { from: EntityLinkValue; to: EntityLinkValue }[];
  kept: EntityLinkValue[];
}

/** Who was added to and removed from a list of links; null when the values are not one. */
export function linkListChange(before: unknown, after: unknown): LinkListChange | null {
  const old = isLinkList(before) ? before : [];
  const next = isLinkList(after) ? after : [];
  const empty = (value: unknown) => value === null || value === undefined || (Array.isArray(value) && value.length === 0);
  if (old.length + next.length === 0 || !(isLinkList(before) || empty(before)) || !(isLinkList(after) || empty(after))) return null;
  const change: LinkListChange = { added: [], removed: old.filter((link) => !next.some((other) => other.id === link.id)), moved: [], kept: [] };
  next.forEach((link) => {
    const previous = old.find((other) => other.id === link.id);
    if (!previous) change.added.push(link);
    else if (previous.version !== link.version) change.moved.push({ from: previous, to: link });
    else change.kept.push(link);
  });
  return change;
}

export const formatWhen = (iso: unknown) => (typeof iso === 'string' && iso ? new Date(iso).toLocaleString() : '—');
