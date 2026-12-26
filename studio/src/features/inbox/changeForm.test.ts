import { describe, expect, it } from 'vitest';
import { changeField, entityChange } from '@/test/entityChange';
import { cannotTake, prefillChangeForm, refusalMessage, withoutUntouched } from './changeForm';
import { FormSchema, submittedValues, validateForm } from './formSchema';

const schema = {
  entityType: 'customer_file',
  fields: [
    { id: 'country', type: 'string', label: 'Country', required: true, defaultValue: 'FR', entityField: 'country' },
    { id: 'name', type: 'string', label: 'Name', required: true, entityField: 'full_name' },
    { id: 'reason', type: 'textarea', label: 'Reason', required: true },
  ],
} as FormSchema;
const change = (name: unknown = 'Amina') => entityChange({ fields: [
  changeField({ name: 'country', before: 'CD', after: 'CD', changed: false }),
  changeField({ name: 'full_name', before: name, after: name, changed: false }),
] });

describe('form of an entity change', () => {
  it('starts from the current values of the entity, not from the form defaults', () => {
    const form = prefillChangeForm(schema, {}, change());
    expect(form.values).toMatchObject({ country: 'CD', name: 'Amina' });
  });

  it('keeps a value the process already holds', () => {
    expect(prefillChangeForm(schema, { country: 'BE' }, change()).values.country).toBe('BE');
  });

  it('submits only what the person changed', () => {
    const form = prefillChangeForm(schema, {}, change());
    const submitted = submittedValues(form.schema, { ...form.values, country: 'BE', reason: 'Moved' });
    expect(withoutUntouched(submitted, form)).toEqual({ country: 'BE', reason: 'Moved' });
  });

  it('submits a prefilled value the person cleared', () => {
    const form = prefillChangeForm(schema, {}, change());
    expect(withoutUntouched({ country: '' }, form)).toEqual({ country: '' });
  });

  it('leaves hidden personal data blank, never required, and never clears it', () => {
    const form = prefillChangeForm(schema, {}, change({ $pii: null }));
    expect(form.values.name).toBeUndefined();
    expect(form.schema.fields[1].help).toContain('Leave this blank to keep it');
    expect(validateForm(form.schema, { ...form.values, reason: 'Moved' })).toEqual({});
    expect(withoutUntouched({ name: '' }, form)).toEqual({});
    expect(withoutUntouched({ name: 'Zoé' }, form)).toEqual({ name: 'Zoé' });
  });

  it('opens an ordinary task form as before', () => {
    const form = prefillChangeForm(schema, {}, null);
    expect(form.values).toEqual({ country: 'FR' });
    expect(withoutUntouched({ country: 'FR' }, form)).toEqual({ country: 'FR' });
  });

  it('says why the person cannot approve', () => {
    const task = { change: change(), approveOutcome: 'approve', message: 'the reason is missing' };
    expect(refusalMessage({ ...task, refusal: null })).toBeNull();
    expect(refusalMessage({ ...task, refusal: 'REQUESTER' })).toContain('You asked for this change');
    expect(refusalMessage({ ...task, refusal: 'AUTHOR' })).toContain('You set some of these values');
    expect(refusalMessage({ ...task, refusal: 'ALREADY_APPROVED' })).toContain('2 different people');
    expect(refusalMessage({ ...task, refusal: 'NOT_READY' })).toBe('the reason is missing');
  });

  it('keeps the task from a person who could never approve it, not from one who can send it back', () => {
    const task = { change: change(), approveOutcome: 'approve', message: null };
    for (const refusal of ['REQUESTER', 'AUTHOR', 'ALREADY_APPROVED'] as const) {
      expect(cannotTake({ ...task, refusal })).toBe(true);
    }
    expect(cannotTake({ ...task, refusal: 'NOT_READY' })).toBe(false);
    expect(cannotTake({ ...task, refusal: null })).toBe(false);
    expect(cannotTake(null)).toBe(false);
  });
});
