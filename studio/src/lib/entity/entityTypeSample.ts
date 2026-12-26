import {
  type EntityField, type EntityListItems, type EntityTypeModel, keyParts,
} from './entityTypeModel';

/** A text that matches a simple pattern (`^[A-Z]{2}$`, `\d{4}-[a-z]+`), or null for one this does not understand. */
export function sampleForPattern(pattern: string): string | null {
  let regex: RegExp;
  try { regex = new RegExp(`^(?:${pattern})$`); } catch { return null; }
  const known = ['CD', 'COD', 'EUR', 'name@example.com', '+243810000000'].find((value) => regex.test(value));
  if (known) return known;
  let rest = pattern.replace(/^\^/, '').replace(/\$$/, '');
  let out = '';
  while (rest) {
    const atom = /^(\[[^\]^][^\]]*\]|\\[dw]|\\?[^\\[\](){}*+?|.^$])(\{(\d+)(?:,\d*)?\}|[*+?])?/.exec(rest);
    if (!atom) return null;
    const token = atom[1];
    const char = token === '\\d' ? '1' : token === '\\w' ? 'a'
      : token.startsWith('[') ? (token[1] === '\\' ? (token[2] === 'd' ? '1' : 'a') : token[1])
        : token.replace('\\', '');
    out += char.repeat(atom[3] ? Number(atom[3]) : atom[2] === '*' || atom[2] === '?' ? 0 : 1);
    rest = rest.slice(atom[0].length);
  }
  return regex.test(out) ? out : null;
}

function sampleText(field: EntityField): string {
  if (field.enum.length) return field.enum[0];
  if (field.pattern) return sampleForPattern(field.pattern) ?? field.name;
  let value = field.label || field.name.replace(/_/g, ' ');
  value = value.charAt(0).toUpperCase() + value.slice(1);
  if (field.min_length !== undefined) value = value.padEnd(Math.min(field.min_length, 200), '.');
  return field.max_length !== undefined ? value.slice(0, field.max_length) : value;
}

/** A value the field would accept. */
export function sampleValue(field: EntityField): unknown {
  switch (field.type) {
    case 'number': case 'integer':
      return Math.min(Math.max(field.type === 'integer' ? 42 : 1250.5, field.minimum ?? -Infinity), field.maximum ?? Infinity);
    case 'boolean': return true;
    case 'date': return '2026-01-15';
    case 'datetime': return '2026-01-15T09:30:00Z';
    case 'enum': return field.enum[0] ?? '';
    case 'object': return sampleData(field.fields);
    case 'list': return field.items ? [sampleItem(field.items, field.name)] : [];
    case 'entity': return { id: '…', type: field.entity_type ?? '…', key: 'KEY-000001', version: 1, chain_sha256: '…' };
    case 'file': return { fileId: '…', name: `${field.name}.pdf`, contentType: 'application/pdf', size: 48213, sha256: '…' };
    default: return sampleText(field);
  }
}

const sampleItem = (items: EntityListItems, name: string): unknown => sampleValue({
  name, type: items.type, label: '', description: '', required: false, classification: 'public', enum: items.enum, fields: items.fields,
  entity_type: items.entity_type });

const sampleData = (fields: EntityField[]): Record<string, unknown> =>
  Object.fromEntries(fields.filter((field) => field.name).map((field) => [field.name, sampleValue(field)]));

const holdsPii = (field: EntityField): boolean => field.classification === 'pii'
  || field.fields.some(holdsPii) || !!field.items?.fields.some(holdsPii);

/** The key an entity of this type could get, e.g. `KYC-CD-000142`. */
export function sampleKey(model: EntityTypeModel): string {
  if (model.fromStartInput !== undefined) return `<${model.fromStartInput || 'start input'}>`;
  return keyParts(model.template ?? '').map((part) => {
    if (part.kind === 'text') return part.text;
    if (part.kind === 'seq') return '142'.padStart(part.digits, '0');
    const field = model.fields.find((candidate) => candidate.name === part.field);
    return field ? String(sampleValue(field)) : `\${${part.field}}`;
  }).join('');
}

/** What a sealed version of this type will hold (`abada.entity.v1`), with invented values. */
export function sampleEntity(model: EntityTypeModel, processKey = 'your_process') {
  const fields = model.fields.filter((field) => field.name);
  return {
    format: 'abada.entity.v1',
    entity: { id: '…', type: model.key, type_version: 1, business_key: sampleKey(model), version: 1 },
    data: Object.fromEntries(fields.map((field) => [field.name, holdsPii(field) ? { $pii: '(encrypted)' } : sampleValue(field)])),
    system: {
      instance_id: '…', process_key: processKey, process_version: 1, started_by: 'alice',
      started_at: '2026-01-15T09:30:00Z', ended_at: '2026-01-15T10:05:00Z', sealed_at: '2026-01-15T10:05:00Z',
    },
    provenance: Object.fromEntries(fields.map((field) => [field.name,
      { source: 'mapping', expression: `\${${field.name}}`, instance_id: '…' }])),
  };
}
