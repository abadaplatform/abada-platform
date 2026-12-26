import {
  FormField, FormFieldType, FormSchema, MAX_TEXT_LENGTH, optionsOf, patternProblem,
} from '@/features/inbox/formSchema';
import type { EntityField, EntityListItems, EntityTypeModel } from '@/lib/entity/entityTypeModel';

/**
 * A form's optional link to an Entity Type: `entityType` names the type and a
 * field's `entityField` the entity field it fills. A linked field takes the
 * entity field's rules; the form may be stricter, never looser.
 *
 * The engine resolves the link when a process is deployed and pins the result
 * (`engine/.../forms/FormEntityLink.java`); this is the same contract, for the
 * designer. Both run `forms/entity-link-conformance.json`.
 */

export type LinkCode = 'no_type' | 'unknown_type' | 'unknown_field' | 'duplicate' | 'type' | 'looser' | 'option';

export interface LinkProblem {
  /** The form field, or '' for the form itself. */
  field: string;
  code: LinkCode;
  message: string;
}

export interface LinkedForm {
  /** The form with the combined rules; the same object when nothing is linked. */
  schema: FormSchema;
  problems: LinkProblem[];
}

const CHOICES: FormFieldType[] = ['select', 'radio'];
const MANY: FormFieldType[] = ['checkbox-group', 'multiselect'];

/** The form field types that can fill an entity field, the default first; empty when none can. */
export function linkableTypes(field: EntityField): FormFieldType[] {
  switch (field.type) {
    // A closed list of values is a choice: free text would accept others.
    case 'string': return field.enum.length > 0 ? CHOICES : ['string', 'textarea', 'email', 'url', ...CHOICES];
    case 'enum': return CHOICES;
    case 'number': return ['number', 'currency'];
    case 'integer': return ['number'];
    case 'boolean': case 'date': case 'datetime': case 'file': return [field.type];
    case 'list': return field.items?.type === 'file' ? ['file']
      : field.items?.type === 'string' || field.items?.type === 'enum' ? MANY : [];
    default: return [];
  }
}

const fits = (field: FormField, entity: EntityField): boolean => linkableTypes(entity).includes(field.type)
  && (field.type !== 'file' || !!field.multiple === (entity.type === 'list'));

/** Whether an existing form field could be linked to an entity field as it is. */
export const canLink = fits;

/** What an entity field is, in the words of a rule list. */
export function describeEntityField(field: EntityField): string {
  if (field.type === 'list') return field.items?.type === 'entity' ? 'a list of links to entities' : `a list of ${field.items?.type ?? 'values'}`;
  if (field.type === 'entity') return 'a link to an entity';
  const parts = [
    field.enum.length > 0 && `one of ${field.enum.join(', ')}`,
    field.pattern && `matching ${field.pattern}`,
  ].filter(Boolean);
  return [field.type, parts.join(', ')].filter(Boolean).join(' ');
}

/** The rules a linked field takes, for the properties panel. */
export function inheritedRules(field: EntityField): string[] {
  const values = field.type === 'list' ? field.items?.enum ?? [] : field.enum;
  return [
    values.length > 0 && `one of: ${values.join(', ')}`,
    field.min_length !== undefined && `at least ${field.min_length} characters`,
    field.max_length !== undefined && `at most ${field.max_length} characters`,
    field.pattern && `matches ${field.pattern}`,
    field.type === 'integer' && 'whole numbers only',
    field.minimum !== undefined && `at least ${field.minimum}`,
    field.maximum !== undefined && `at most ${field.maximum}`,
  ].filter((rule): rule is string => typeof rule === 'string');
}

function accepts(entity: Pick<EntityField, 'enum' | 'pattern' | 'min_length' | 'max_length'> | EntityListItems, value: string): boolean {
  if (entity.enum.length > 0 && !entity.enum.includes(value)) return false;
  if (!('name' in entity)) return true;
  const { pattern, min_length: min = 0, max_length: max = Infinity } = entity as EntityField;
  const length = Array.from(value).length;
  if (length < min || length > max) return false;
  if (!pattern) return true;
  try {
    return new RegExp(pattern, 'u').test(value);
  } catch {
    return true; // Only the engine can read this pattern.
  }
}

function combine(field: FormField, entity: EntityField): { field: FormField; problems: LinkProblem[] } {
  const next: FormField = { ...field };
  const problems: LinkProblem[] = [];
  const at = `'${field.label || field.id}'`;
  const bound = (rule: 'min' | 'max' | 'minLength' | 'maxLength', limit: number | undefined) => {
    if (limit === undefined) return;
    const own = field[rule];
    if (own === undefined || own === null) {
      next[rule] = limit;
    } else if (typeof own === 'number' && (rule.startsWith('min') ? own < limit : own > limit)) {
      problems.push({ field: field.id, code: 'looser',
        message: `${at}: ${rule} ${own} accepts values '${entity.name}' refuses (${rule} ${limit})` });
    }
  };
  const options = (allowed: EntityField | EntityListItems) => {
    if (!field.options?.length) {
      if (allowed.enum.length > 0) next.options = [...allowed.enum];
      return;
    }
    const refused = optionsOf(field).map((option) => option.value).filter((value) => !accepts(allowed, value));
    if (refused.length > 0) {
      problems.push({ field: field.id, code: 'option',
        message: `${at} offers ${refused.map((value) => `'${value}'`).join(', ')}, which '${entity.name}' refuses: it is ${describeEntityField(entity)}` });
    }
  };
  switch (field.type) {
    case 'select': case 'radio': options(entity); break;
    case 'multiselect': case 'checkbox-group': if (entity.items) options(entity.items); break;
    case 'string': case 'textarea': case 'email': case 'url':
      bound('minLength', entity.min_length);
      // A form text is capped anyway; a larger limit adds nothing.
      if ((entity.max_length ?? Infinity) < MAX_TEXT_LENGTH) bound('maxLength', entity.max_length);
      if (entity.pattern && !patternProblem(entity.pattern)) next.entityPattern = entity.pattern;
      break;
    case 'number': case 'currency':
      bound('min', entity.minimum);
      bound('max', entity.maximum);
      if (entity.type === 'integer') next.integer = true;
      break;
    default: break;
  }
  return { field: next, problems };
}

/**
 * The form as a deployment would pin it, and what would stop that deployment.
 * `types` is null while the project's types are not loaded: nothing is judged.
 */
export function linkForm(schema: FormSchema, types: EntityTypeModel[] | null): LinkedForm {
  const problems: LinkProblem[] = [];
  if (!schema.entityType) {
    for (const field of schema.fields ?? []) {
      if (field.entityField) {
        problems.push({ field: field.id, code: 'no_type', message: `'${field.label || field.id}' names an entity field but the form names no entity type` });
      }
    }
    return { schema, problems };
  }
  if (types === null) return { schema, problems };
  const type = types.find((candidate) => candidate.key === schema.entityType);
  if (!type) {
    return { schema, problems: [{ field: '', code: 'unknown_type',
      message: `Entity type '${schema.entityType}' does not exist in this project; add it under resources/ or unlink the form` }] };
  }
  const used = new Set<string>();
  const fields = (schema.fields ?? []).map((field) => {
    if (!field.entityField) return field;
    const at = `'${field.label || field.id}'`;
    const refuse = (code: LinkCode, message: string) => {
      problems.push({ field: field.id, code, message });
      return field;
    };
    const entity = type.fields.find((candidate) => candidate.name === field.entityField);
    if (!entity) return refuse('unknown_field', `${at} is linked to '${field.entityField}', which '${type.key}' does not declare`);
    if (used.has(entity.name)) return refuse('duplicate', `${at} is linked to '${entity.name}', which another field already fills`);
    used.add(entity.name);
    if (!fits(field, entity)) {
      return refuse('type', `${at} is a ${field.type} and cannot fill '${entity.name}', ${describeEntityField(entity)}`);
    }
    const { entityPattern: _pattern, integer: _integer, ...own } = field;
    const combined = combine(own, entity);
    problems.push(...combined.problems);
    return combined.field;
  });
  return { schema: { ...schema, fields }, problems };
}

/** `birth_date` → `Birth date`. */
const labelOf = (field: EntityField): string => field.label
  || (field.name.charAt(0).toUpperCase() + field.name.slice(1)).replace(/_/g, ' ');

/**
 * The form field an entity field is dragged in as, or null when no form field
 * can fill it. Rules are not copied: they stay in the Entity Type, so a change
 * there reaches the form with the next deployment.
 */
export function entityFieldForm(entity: EntityField): FormField | null {
  const [type] = linkableTypes(entity);
  if (!type) return null;
  return {
    id: entity.name,
    type,
    label: labelOf(entity),
    // Choices the entity leaves open must be listed here.
    ...(MANY.includes(type) && !entity.items?.enum.length && { options: ['Option 1', 'Option 2'] }),
    ...(type === 'file' && entity.type === 'list' && { multiple: true }),
    ...(entity.description && { help: entity.description }),
    // Required on a yes/no field means "must be yes": a default is what guarantees an answer.
    ...(entity.required && (type === 'boolean' ? { defaultValue: false } : { required: true })),
    entityField: entity.name,
  };
}
