import type { TaskEntityChangeDTO } from '@/api/engine';
import { isHiddenPii } from '@/features/operations/entityFormat';
import { FormSchema, formValuesFromSchema } from './formSchema';

/** A task form opened on an existing entity: its linked fields start from the entity's current values. */
export interface ChangeForm {
  schema: FormSchema;
  values: Record<string, unknown>;
  /** Variable name to the entity's current value, for the fields nobody has set in this process yet. */
  prefilled: Record<string, unknown>;
  /** Fields whose current value is personal data this person may not read. */
  hidden: string[];
}

const HIDDEN_HELP = 'The current value is personal data you cannot read. Leave this blank to keep it.';

/**
 * Prefills a form from the entity it changes. A value already set in the
 * process wins, and a form default never replaces what the entity holds.
 */
export function prefillChangeForm(schema: FormSchema, variables: Record<string, unknown>,
  change: TaskEntityChangeDTO['change'] | null): ChangeForm {
  const current = new Map((change?.fields ?? []).map((field) => [field.name, field.before]));
  const prefilled: Record<string, unknown> = {};
  const hidden: string[] = [];
  const fields = schema.fields.map((field) => {
    if (!field.entityField || variables[field.id] !== undefined || !current.has(field.entityField)) return field;
    const value = current.get(field.entityField);
    if (value === null || value === undefined) return field;
    if (!isHiddenPii(value)) {
      prefilled[field.id] = value;
      return field;
    }
    hidden.push(field.id);
    // The engine still knows the value, so a blank answer keeps it even when the field is required.
    return { ...field, required: false, defaultValue: undefined, help: HIDDEN_HELP };
  });
  const opened = { ...schema, fields };
  return { schema: opened, values: formValuesFromSchema(opened, { ...variables, ...prefilled }), prefilled, hidden };
}

const same = (first: unknown, second: unknown) => JSON.stringify(first) === JSON.stringify(second);

/** What to submit: a prefilled field left as it was, or a hidden one left blank, is not part of the change. */
export function withoutUntouched(submitted: Record<string, unknown>,
  form: Pick<ChangeForm, 'prefilled' | 'hidden'>): Record<string, unknown> {
  return Object.fromEntries(Object.entries(submitted).filter(([name, value]) => (
    form.hidden.includes(name) ? value !== '' && value !== null && value !== undefined
      : !(name in form.prefilled) || !same(form.prefilled[name], value))));
}

/** True when the engine refuses this person the task itself: they could never approve it. */
export const cannotTake = (task: TaskEntityChangeDTO | null): boolean => (
  !!task?.refusal && task.refusal !== 'NOT_READY');

/** Why the person at a task cannot approve the change, in the second person; null when they can. */
export function refusalMessage(task: TaskEntityChangeDTO): string | null {
  switch (task.refusal) {
    case 'REQUESTER': return 'You asked for this change, so someone else has to approve it.';
    case 'AUTHOR': return 'You set some of these values, so someone else has to approve them.';
    case 'ALREADY_APPROVED':
      return `You already approved this change. It needs ${task.change.approvalsNeeded} different people.`;
    case 'NOT_READY': return task.message;
    default: return null;
  }
}
