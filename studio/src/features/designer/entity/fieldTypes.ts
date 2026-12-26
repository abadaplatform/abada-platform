import type { Classification, EntityFieldType, NodePath } from '@/lib/entity/entityTypeModel';
import type { AplValidationIssue } from '@/api/apl';

export const FIELD_PALETTE: { type: EntityFieldType; label: string; glyph: string }[] = [
  { type: 'string', label: 'Text', glyph: 'Aa' },
  { type: 'number', label: 'Number', glyph: '#' },
  { type: 'integer', label: 'Integer', glyph: '1' },
  { type: 'boolean', label: 'Yes / no', glyph: '◐' },
  { type: 'date', label: 'Date', glyph: '▦' },
  { type: 'datetime', label: 'Date & time', glyph: '◷' },
  { type: 'enum', label: 'Choice', glyph: '▾' },
  { type: 'object', label: 'Object', glyph: '{ }' },
  { type: 'list', label: 'List', glyph: '≡' },
  { type: 'file', label: 'File', glyph: '⇪' },
  { type: 'entity', label: 'Entity link', glyph: '→' },
];

export const paletteOf = (type: EntityFieldType) => FIELD_PALETTE.find((item) => item.type === type)!;

export const CLASSIFICATION_INFO: Record<Classification, { label: string; tone: string; hint: string }> = {
  public: { label: 'public', tone: 'border-hairline text-sand', hint: 'No special handling.' },
  sensitive: { label: 'sensitive', tone: 'border-saffron/50 text-saffron', hint: 'Changing it can need more approvals.' },
  pii: { label: 'pii', tone: 'border-amethyst-bright/50 text-amethyst-bright', hint: 'Personal data: encrypted in the sealed entity.' },
};

export const samePath = (a: NodePath | null, b: NodePath): boolean => a !== null && a.join('.') === b.join('.');

/** The issues at or under a place in the document. */
export const issuesUnder = (issues: AplValidationIssue[], path: NodePath): AplValidationIssue[] => {
  const pointer = `/${path.join('/')}`;
  return issues.filter((issue) => issue.path === pointer || issue.path?.startsWith(`${pointer}/`));
};

/** The message without the pointer the engine puts in front of a schema error. */
export const issueText = (issue: AplValidationIssue): string =>
  (issue.path && issue.message.startsWith(`${issue.path}: `) ? issue.message.slice(issue.path.length + 2) : issue.message);

/** The deepest field an issue is about, or null for the type itself. */
export function issueField(issue: AplValidationIssue): NodePath | null {
  const match = /^\/fields\/\d+(?:\/(?:items\/)?fields\/\d+)*/.exec(issue.path ?? '');
  return match ? match[0].slice(1).split('/').map((part) => (/^\d+$/.test(part) ? Number(part) : part)) : null;
}
