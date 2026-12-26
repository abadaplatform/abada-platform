import { describe, expect, it } from 'vitest';
import source from '../../../../engine/src/test/resources/forms/entity-link-conformance.json?raw';
import demoForm from '../../../../examples/entity-demo/forms/customer-identity.json?raw';
import demoType from '../../../../examples/entity-demo/resources/customer_file.entity.yaml?raw';
import { checkSubmission, formProblems, type FormSchema } from '@/features/inbox/formSchema';
import { readEntityType, type EntityTypeModel } from '@/lib/entity/entityTypeModel';
import { entityFieldForm, linkForm, linkableTypes } from './entityLink';

/** The Studio side of the shared fixture; the engine runs the same file (FormEntityLinkTest). */
interface Fixture {
  type: unknown;
  cases: { name: string; form: FormSchema; effective?: Record<string, Record<string, unknown>>; problems: [string, string][] }[];
  submissions: { form: FormSchema; cases: { name: string; set: Record<string, unknown>; violations: [string, string][] }[] };
}
const fixture = JSON.parse(source) as Fixture;
const modelOf = (text: string): EntityTypeModel => {
  const read = readEntityType(text);
  if (!read.model) throw new Error(read.error);
  return read.model;
};
const type = modelOf(JSON.stringify(fixture.type));

describe('entity link conformance', () => {
  it.each(fixture.cases)('$name', ({ form, effective = {}, problems }) => {
    const result = linkForm(form, [type]);
    expect(result.problems.map((problem) => [problem.field, problem.code])).toEqual(problems);
    for (const [id, rules] of Object.entries(effective)) {
      const field = result.schema.fields.find((candidate) => candidate.id === id) as unknown as Record<string, unknown>;
      for (const [rule, value] of Object.entries(rules)) expect(field[rule] ?? null, `${id}.${rule}`).toEqual(value);
    }
    if (problems.length === 0) expect(formProblems(result.schema)).toEqual([]);
  });

  const submitted = linkForm(fixture.submissions.form, [type]).schema;
  it.each(fixture.submissions.cases)('$name', ({ set, violations }) => {
    expect(checkSubmission(submitted, set).violations.map((violation) => [violation.field, violation.rule])).toEqual(violations);
  });
});

describe('linkForm', () => {
  it('returns an unlinked form as it is', () => {
    const form: FormSchema = { fields: [{ id: 'a', type: 'string', label: 'A' }] };
    expect(linkForm(form, [type]).schema).toBe(form);
  });

  it('does not judge a link while the types are not known yet', () => {
    const form: FormSchema = { entityType: 'customer_file', fields: [{ id: 'risk', type: 'select', label: 'R', entityField: 'risk' }] };
    expect(linkForm(form, null).problems).toEqual([]);
    expect(linkForm(form, null).schema).toBe(form);
  });

  it('the demo form agrees with the demo type', () => {
    const result = linkForm(JSON.parse(demoForm) as FormSchema, [modelOf(demoType)]);
    expect(result.problems).toEqual([]);
    expect(formProblems(result.schema)).toEqual([]);
  });
});

describe('entityFieldForm', () => {
  const field = (name: string) => entityFieldForm(type.fields.find((candidate) => candidate.name === name)!);

  it('makes a form field of the matching type, with no copied rule', () => {
    expect(field('full_name')).toEqual({ id: 'full_name', type: 'string', label: 'Full name', required: true, entityField: 'full_name' });
    expect(field('risk')).toEqual({ id: 'risk', type: 'select', label: 'Risk', entityField: 'risk' });
    expect(field('sectors')).toMatchObject({ type: 'checkbox-group' });
    expect(field('proofs')).toMatchObject({ type: 'file', multiple: true });
    // "Required" on a yes/no field means "must be yes"; an answer is guaranteed by a default instead.
    expect(field('resident')).toEqual({ id: 'resident', type: 'boolean', label: 'Resident', defaultValue: false, entityField: 'resident' });
  });

  it('says which entity fields no form field can fill', () => {
    expect(field('address')).toBeNull();
    expect(field('scores')).toBeNull();
  });

  it('every field it makes passes the link check', () => {
    const fields = type.fields.map(entityFieldForm).filter((made) => made !== null);
    const result = linkForm({ entityType: type.key, fields }, [type]);
    expect(result.problems).toEqual([]);
    expect(formProblems(result.schema)).toEqual([]);
    type.fields.forEach((candidate) => {
      const made = entityFieldForm(candidate);
      expect(linkableTypes(candidate)).toEqual(made ? expect.arrayContaining([made.type]) : []);
    });
  });
});
