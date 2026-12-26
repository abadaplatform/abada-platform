import { type Document, LineCounter, isCollection, isMap, isNode, isSeq, parseDocument } from 'yaml';

/**
 * The Entity Type editor's document (ADR-004, B1). The YAML source is the only
 * state: the graphical editor reads a model from it and writes each change back
 * into the YAML tree, so comments and anything the editor does not show survive.
 * The engine is the validator (`entity-type-v1.schema.json` and its rules); reading
 * here is lenient so that a half-finished document can still be edited.
 */

export const FIELD_TYPES = ['string', 'number', 'integer', 'boolean', 'date', 'datetime', 'enum', 'object', 'list', 'file', 'entity'] as const;
export type EntityFieldType = (typeof FIELD_TYPES)[number];
export const CLASSIFICATIONS = ['public', 'sensitive', 'pii'] as const;
export type Classification = (typeof CLASSIFICATIONS)[number];

/** Where a node sits in the document: `['fields', 2, 'items', 'fields', 0]`. */
export type NodePath = (string | number)[];

export interface EntityListItems {
  type: EntityFieldType;
  /** The Entity Type a link points to. */
  entity_type?: string;
  enum: string[];
  fields: EntityField[];
}

export interface EntityField {
  name: string;
  type: EntityFieldType;
  label: string;
  description: string;
  required: boolean;
  classification: Classification;
  enum: string[];
  pattern?: string;
  min_length?: number;
  max_length?: number;
  minimum?: number;
  maximum?: number;
  /** The Entity Type a link points to. */
  entity_type?: string;
  /** Sub-fields of an object. */
  fields: EntityField[];
  /** Item type of a list. */
  items?: EntityListItems;
}

export interface Approvals { min?: number; four_eyes?: boolean }

export interface ChangeProcess {
  key: string;
  fields: string[];
  approvals?: Approvals;
}

export interface EntityTypeModel {
  key: string;
  name: string;
  description: string;
  owner: string;
  template?: string;
  fromStartInput?: string;
  fields: EntityField[];
  approvals: Approvals;
  sensitiveFieldsNeed?: number;
  processes: ChangeProcess[];
  retentionYears?: number;
  legalHoldAllowed: boolean;
}

export type EntityTypeRead =
  | { model: EntityTypeModel; error?: undefined }
  /** The text is not a document the design view can show; `line` is zero-based. */
  | { model?: undefined; error: string; line: number };

export const FIELD_NAME = /^[a-z][a-z0-9_]{0,63}$/;
export const TYPE_KEY = /^[a-z][a-z0-9_-]{0,127}$/;

// The engine reads YAML 1.1: `compat` quotes a text such as `yes` or `1_000`, which it would read as another type.
const open = (source: string, lineCounter?: LineCounter): Document.Parsed =>
  parseDocument(source, { compat: 'yaml-1.1', lineCounter });

const record = (value: unknown): Record<string, unknown> =>
  (value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {});
const list = (value: unknown): unknown[] => (Array.isArray(value) ? value : []);
const text = (value: unknown): string => (value === undefined || value === null || typeof value === 'object' ? '' : String(value));
const number = (value: unknown): number | undefined => (typeof value === 'number' ? value : undefined);
const oneOf = <T extends string>(options: readonly T[], value: unknown, fallback: T): T =>
  (options.includes(value as T) ? value as T : fallback);

const readField = (value: unknown): EntityField => {
  const raw = record(value);
  const items = raw.items === undefined ? undefined : record(raw.items);
  return {
    name: text(raw.name),
    type: oneOf(FIELD_TYPES, raw.type, 'string'),
    label: text(raw.label),
    description: text(raw.description),
    required: raw.required === true,
    classification: oneOf(CLASSIFICATIONS, raw.classification, 'public'),
    enum: list(raw.enum).map(text),
    pattern: raw.pattern === undefined ? undefined : text(raw.pattern),
    min_length: number(raw.min_length),
    max_length: number(raw.max_length),
    minimum: number(raw.minimum),
    maximum: number(raw.maximum),
    entity_type: raw.entity_type === undefined ? undefined : text(raw.entity_type),
    fields: list(raw.fields).map(readField),
    ...(items && { items: {
      type: oneOf(FIELD_TYPES, items.type, 'string'),
      entity_type: items.entity_type === undefined ? undefined : text(items.entity_type),
      enum: list(items.enum).map(text),
      fields: list(items.fields).map(readField),
    } }),
  };
};

const readApprovals = (value: unknown): Approvals => {
  const raw = record(value);
  return { min: number(raw.min), four_eyes: typeof raw.four_eyes === 'boolean' ? raw.four_eyes : undefined };
};

export function readEntityType(source: string): EntityTypeRead {
  const lines = new LineCounter();
  const doc = open(source, lines);
  const problem = doc.errors[0];
  if (problem) {
    return { error: problem.message.split('\n')[0].replace(/ at line \d+, column \d+:?$/, ''), line: (problem.linePos?.[0].line ?? 1) - 1 };
  }
  if (!isMap(doc.contents)) return { error: 'An Entity Type is a YAML mapping (version, kind, metadata, fields…)', line: 0 };
  for (const [path, check, message] of [
    [['metadata'], isMap, '"metadata" must be a mapping'],
    [['business_key'], isMap, '"business_key" must be a mapping'],
    [['fields'], isSeq, '"fields" must be a list'],
    [['change'], isMap, '"change" must be a mapping'],
    [['change', 'defaults'], isMap, '"change.defaults" must be a mapping'],
    [['change', 'processes'], isSeq, '"change.processes" must be a list'],
    [['retention'], isMap, '"retention" must be a mapping'],
  ] as [NodePath, (node: unknown) => boolean, string][]) {
    if (doc.hasIn(path) && !check(doc.getIn(path, true))) return { error: message, line: lineOf(doc, lines, path) };
  }
  let root: Record<string, unknown>;
  try {
    root = record(doc.toJS());
  } catch (reason) {
    return { error: reason instanceof Error ? reason.message : String(reason), line: 0 };
  }
  const metadata = record(root.metadata);
  const businessKey = record(root.business_key);
  const change = record(root.change);
  const defaults = record(change.defaults);
  const retention = record(root.retention);
  return { model: {
    key: text(metadata.key),
    name: text(metadata.name),
    description: text(metadata.description),
    owner: text(metadata.owner),
    template: businessKey.template === undefined ? undefined : text(businessKey.template),
    fromStartInput: businessKey.from_start_input === undefined ? undefined : text(businessKey.from_start_input),
    fields: list(root.fields).map(readField),
    approvals: readApprovals(defaults.approvals),
    sensitiveFieldsNeed: number(defaults.sensitive_fields_need),
    processes: list(change.processes).map((value) => {
      const raw = record(value);
      return { key: text(raw.key), fields: list(raw.fields).map(text),
        ...(raw.approvals !== undefined && { approvals: readApprovals(raw.approvals) }) };
    }),
    retentionYears: number(retention.years),
    legalHoldAllowed: retention.legal_hold !== 'not_allowed',
  } };
}

function lineOf(doc: Document, lines: LineCounter, path: NodePath): number {
  for (let depth = path.length; depth > 0; depth--) {
    const parent = depth === 1 ? doc.contents : doc.getIn(path.slice(0, depth - 1), true);
    const last = path[depth - 1];
    // A mapping entry starts at its key, which is where a reader looks.
    const pair = isMap(parent) ? parent.items.find((item) => String(isNode(item.key) ? item.key.toJSON() : item.key) === String(last)) : undefined;
    const node = pair ? pair.key : isSeq(parent) ? parent.items[Number(last)] : undefined;
    if (isNode(node) && node.range) return lines.linePos(node.range[0]).line - 1;
  }
  return 0;
}

/** A JSON Pointer from the engine as a document path. */
export const pointerPath = (pointer: string | undefined): NodePath => (pointer ?? '').split('/').filter(Boolean)
  .map((part) => part.replace(/~1/g, '/').replace(/~0/g, '~')).map((part) => (/^\d+$/.test(part) ? Number(part) : part));

/** The zero-based line an engine issue points at: its node, or the nearest one that exists. */
export function pointerLine(source: string, pointer: string | undefined): number {
  const lines = new LineCounter();
  return lineOf(open(source, lines), lines, pointerPath(pointer));
}

/** Applies one change to the YAML tree, untouched lines kept. The caller has checked that the source reads. */
export function edit(source: string, change: (doc: Document) => void): string {
  const doc = open(source);
  const normalised = doc.toString({ lineWidth: 0 });
  change(doc);
  return keepLines(source, normalised, doc.toString({ lineWidth: 0 }));
}

/**
 * Writing a YAML tree normalises spacing (aligned columns, `[a, b]`). Lines the
 * change did not touch get their original text back, so a Git diff shows the
 * change alone.
 */
function keepLines(source: string, normalised: string, next: string): string {
  if (source === normalised) return next;
  const original = source.split('\n');
  const before = normalised.split('\n');
  if (original.length !== before.length) return next;
  const texts = new Map<string, string>();
  const ambiguous = new Set<string>();
  before.forEach((line, index) => {
    if (texts.has(line) && texts.get(line) !== original[index]) ambiguous.add(line);
    texts.set(line, original[index]);
  });
  const result = next.split('\n').map((line) => (ambiguous.has(line) ? line : texts.get(line) ?? line)).join('\n');
  return JSON.stringify(open(result).toJS()) === JSON.stringify(open(next).toJS()) ? result : next;
}

const isEmpty = (value: unknown): boolean => value === undefined || value === '' || (Array.isArray(value) && value.length === 0);

/** Sets a value, or removes the entry (and the parents it leaves empty) when there is none. */
function put(doc: Document, path: NodePath, value: unknown): void {
  if (!isEmpty(value)) {
    if (value !== null && typeof value === 'object') {
      const node = doc.createNode(value);
      if (Array.isArray(value) && value.every((entry) => typeof entry !== 'object') && isCollection(node)) node.flow = true;
      doc.setIn(path, node);
    } else {
      doc.setIn(path, value);
    }
    return;
  }
  doc.deleteIn(path);
  for (let depth = path.length - 1; depth > 0; depth--) {
    const parent = doc.getIn(path.slice(0, depth), true);
    if (!isMap(parent) || parent.items.length > 0 || typeof path[depth - 1] === 'number') return;
    doc.deleteIn(path.slice(0, depth));
  }
}

/** Sets values under a node; an empty value removes the entry. */
export const patchAt = (source: string, path: NodePath, patch: Record<string, unknown>): string => edit(source, (doc) => {
  Object.entries(patch).forEach(([key, value]) => put(doc, [...path, key], value));
});

export const patchMetadata = (source: string, patch: Partial<Record<'key' | 'name' | 'description' | 'owner', string>>): string =>
  edit(source, (doc) => Object.entries(patch).forEach(([key, value]) => {
    // key and name are required: they stay, empty, for the engine to report on their line.
    if (key === 'key' || key === 'name') doc.setIn(['metadata', key], value);
    else put(doc, ['metadata', key], value);
  }));

export const setBusinessKey = (source: string, value: { template: string } | { from_start_input: string }): string =>
  edit(source, (doc) => {
    const [[key, content]] = Object.entries(value);
    doc.deleteIn(['business_key', key === 'template' ? 'from_start_input' : 'template']);
    doc.setIn(['business_key', key], content);
  });

/** Constraints each type may carry (the engine refuses the others). */
const CONSTRAINTS: Partial<Record<EntityFieldType, string[]>> = {
  string: ['enum', 'pattern', 'min_length', 'max_length'],
  number: ['minimum', 'maximum'], integer: ['minimum', 'maximum'],
  enum: ['enum'], object: ['fields'], list: ['items'], entity: ['entity_type'],
};
const ALL_CONSTRAINTS = ['enum', 'pattern', 'min_length', 'max_length', 'minimum', 'maximum', 'fields', 'items', 'entity_type'];
const typeDefaults = (type: EntityFieldType): Record<string, unknown> => (type === 'enum' ? { enum: ['option_1', 'option_2'] }
  : type === 'list' ? { items: { type: 'string' } } : {});

/** Changes the type of a field (or of a list's items) and drops the constraints the new type cannot carry. */
export const setFieldType = (source: string, path: NodePath, type: EntityFieldType): string => edit(source, (doc) => {
  doc.setIn([...path, 'type'], type);
  const allowed = CONSTRAINTS[type] ?? [];
  ALL_CONSTRAINTS.filter((name) => !allowed.includes(name)).forEach((name) => doc.deleteIn([...path, name]));
  Object.entries(typeDefaults(type)).forEach(([name, value]) => {
    if (!doc.hasIn([...path, name])) put(doc, [...path, name], value);
  });
});

/** The fields declared at a list path (`['fields']`, `['fields', 1, 'fields']`…). */
export function fieldsAt(model: EntityTypeModel, listPath: NodePath): EntityField[] {
  let current: unknown = model;
  for (const step of listPath) current = (current as Record<string | number, unknown> | undefined)?.[step];
  return Array.isArray(current) ? current as EntityField[] : [];
}

export const fieldAt = (model: EntityTypeModel, path: NodePath): EntityField | undefined =>
  (typeof path[path.length - 1] === 'number' ? fieldsAt(model, path.slice(0, -1))[Number(path[path.length - 1])] : undefined);

const freeName = (taken: string[], base: string): string => {
  if (!taken.includes(base)) return base;
  let n = 2;
  while (taken.includes(`${base}_${n}`)) n++;
  return `${base}_${n}`;
};

export function addField(source: string, model: EntityTypeModel, listPath: NodePath, type: EntityFieldType,
  index?: number): { source: string; path: NodePath } {
  const siblings = fieldsAt(model, listPath);
  const at = Math.min(index ?? siblings.length, siblings.length);
  const name = freeName(siblings.map((field) => field.name), type === 'string' ? 'text' : type);
  const next = edit(source, (doc) => {
    const node = doc.createNode({ name, type, ...typeDefaults(type) });
    if (isMap(node)) {
      const values = node.get('enum', true);
      if (isSeq(values)) values.flow = true;
    }
    const seq = doc.getIn(listPath, true);
    if (!isSeq(seq)) {
      doc.setIn(listPath, doc.createNode([node]));
      return;
    }
    // A new row is written the way its neighbours are.
    const neighbour = seq.items[Math.max(0, at - 1)];
    if (isMap(neighbour) && isMap(node)) node.flow = neighbour.flow;
    seq.items.splice(at, 0, node);
  });
  return { source: next, path: [...listPath, at] };
}

/** Moves a field among its siblings; `to` is its index afterwards. */
export function moveField(source: string, path: NodePath, to: number): { source: string; path: NodePath } {
  const listPath = path.slice(0, -1);
  const from = Number(path[path.length - 1]);
  let at = from;
  const next = edit(source, (doc) => {
    const seq = doc.getIn(listPath, true);
    if (!isSeq(seq)) return;
    at = Math.max(0, Math.min(to, seq.items.length - 1));
    seq.items.splice(at, 0, ...seq.items.splice(from, 1));
  });
  return at === from ? { source, path } : { source: next, path: [...listPath, at] };
}

/** Removes a field, and its name from the change processes that listed it. */
export const removeField = (source: string, model: EntityTypeModel, path: NodePath): string => edit(source, (doc) => {
  const name = fieldAt(model, path)?.name;
  const listPath = path.slice(0, -1);
  doc.deleteIn(path);
  // `fields` of an object may be absent but not empty.
  if (listPath.length > 1 && fieldsAt(model, listPath).length === 1) doc.deleteIn(listPath);
  if (path.length !== 2) return;
  model.processes.forEach((process, index) => {
    const at = process.fields.indexOf(name ?? '');
    if (at >= 0) doc.deleteIn(['change', 'processes', index, 'fields', at]);
  });
});

/** Renames a field; the business key and the change processes that name a top-level field follow. */
export const renameField = (source: string, model: EntityTypeModel, path: NodePath, name: string): string => edit(source, (doc) => {
  const old = fieldAt(model, path)?.name;
  doc.setIn([...path, 'name'], name);
  if (path.length !== 2 || !old) return;
  if (model.template !== undefined) {
    const template = keyTemplate(keyParts(model.template).map((part) => (part.kind === 'field' && part.field === old ? { ...part, field: name } : part)));
    if (template !== model.template) doc.setIn(['business_key', 'template'], template);
  }
  model.processes.forEach((process, index) => process.fields.forEach((field, at) => {
    if (field === old) doc.setIn(['change', 'processes', index, 'fields', at], name);
  }));
});

export const addChangeProcess = (source: string, key: string): string => edit(source, (doc) => {
  const node = doc.createNode({ key, fields: [] as string[] });
  const seq = doc.getIn(['change', 'processes'], true);
  if (isSeq(seq)) seq.items.push(node);
  else doc.setIn(['change', 'processes'], doc.createNode([node]));
});

export const removeChangeProcess = (source: string, index: number): string => edit(source, (doc) => {
  doc.deleteIn(['change', 'processes', index]);
  const seq = doc.getIn(['change', 'processes'], true);
  if (isSeq(seq) && seq.items.length === 0) put(doc, ['change', 'processes'], undefined);
});

/** Ticks or unticks one field a change process may change; the list keeps the order of the type's fields. */
export const toggleProcessField = (source: string, model: EntityTypeModel, index: number, field: string): string =>
  edit(source, (doc) => {
    const current = model.processes[index].fields;
    const known = model.fields.map((candidate) => candidate.name);
    const next = current.includes(field) ? current.filter((name) => name !== field)
      : [...current, field].sort((a, b) => known.indexOf(a) - known.indexOf(b));
    const node = doc.createNode(next);
    if (isCollection(node)) node.flow = true;
    doc.setIn(['change', 'processes', index, 'fields'], node);
  });

/* Business key */

export type KeyPart =
  | { kind: 'text'; text: string }
  | { kind: 'field'; field: string }
  | { kind: 'seq'; digits: number };

/** The parts of a template. Text the engine will refuse stays as text, so nothing is lost. */
export function keyParts(template: string): KeyPart[] {
  const parts: KeyPart[] = [];
  let last = 0;
  const literal = (value: string) => {
    if (!value) return;
    const previous = parts[parts.length - 1];
    if (previous?.kind === 'text') previous.text += value;
    else parts.push({ kind: 'text', text: value });
  };
  for (const match of template.matchAll(/\$\{\s*(?:seq:(\d{1,2})|([a-z][a-z0-9_]*))\s*\}/g)) {
    literal(template.slice(last, match.index));
    parts.push(match[1] ? { kind: 'seq', digits: Number(match[1]) } : { kind: 'field', field: match[2] });
    last = match.index + match[0].length;
  }
  literal(template.slice(last));
  return parts;
}

export const keyTemplate = (parts: KeyPart[]): string => parts.map((part) => (part.kind === 'text' ? part.text
  : part.kind === 'field' ? `\${${part.field}}` : `\${seq:${part.digits}}`)).join('');

/** Why a field cannot be part of the business key, or null when it can (the engine's rule). */
export function keyFieldProblem(field: EntityField): string | null {
  if (!['string', 'number', 'integer', 'enum', 'date'].includes(field.type)) return field.type === 'entity' ? 'a link cannot be in a key' : `a ${field.type} cannot be in a key`;
  if (field.classification === 'pii') return 'personal data cannot be in a key';
  if (!field.required) return 'must be required';
  return null;
}

/* New types and files */

export const entityKeyOf = (name: string): string => name.normalize('NFD').replace(/[\u0300-\u036f]/g, '').toLowerCase()
  .replace(/[^a-z0-9]+/g, '_').replace(/^[^a-z]+|_+$/g, '').slice(0, 128);

export const newEntityTypeSource = (): string => `version: abada.io/v1
kind: EntityType
metadata:
  key: new_entity
  name: New entity
business_key:
  template: ENT-\${seq:6}
fields:
  - name: title
    type: string
    required: true
`;

export const entityTypeFileName = (key: string): string => `${key}.entity.yaml`;
