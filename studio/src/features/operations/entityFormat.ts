/** Key of the object that replaces a pii value the caller may not read (engine: EntityReader.PII_MARKER). */
const PII_MARKER = '$pii';

export const isHiddenPii = (value: unknown) =>
  typeof value === 'object' && value !== null && !Array.isArray(value)
  && Object.keys(value).length === 1 && PII_MARKER in value;

export const formatWhen = (iso: unknown) => (typeof iso === 'string' && iso ? new Date(iso).toLocaleString() : '—');
