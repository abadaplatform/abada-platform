import { describe, expect, it } from 'vitest';
import {
  addChangeProcess, addField, entityKeyOf, keyParts, keyTemplate, moveField, newEntityTypeSource, patchAt, patchMetadata, pointerLine,
  readEntityType, removeChangeProcess, removeField, renameField, setBusinessKey, setFieldType, toggleProcessField,
} from './entityTypeModel';
import company from '../../../../examples/entity-links-demo/resources/company.entity.yaml?raw';
import kyc from '../../../../examples/entity-types/customer_kyc.entity.yaml?raw';
import { sampleEntity, sampleForPattern, sampleKey } from './entityTypeSample';
import { breakingChanges, usesOfType } from './entityTypeUsage';

const modelOf = (source: string) => {
  const read = readEntityType(source);
  if (!read.model) throw new Error(read.error);
  return read.model;
};

describe('reading an Entity Type', () => {
  it('reads the documented example', () => {
    const model = modelOf(kyc);
    expect(model.key).toBe('customer_kyc');
    expect(model.template).toBe('KYC-${country}-${seq:6}');
    expect(model.fields.map((field) => field.name)).toEqual(['full_name', 'address', 'country', 'risk_level', 'status', 'id_document', 'owners']);
    expect(model.fields[1].fields.map((field) => field.name)).toEqual(['street', 'city']);
    expect(model.fields[3]).toMatchObject({ type: 'enum', enum: ['low', 'medium', 'high'], classification: 'sensitive' });
    expect(model.processes[1]).toEqual({ key: 'kyc_risk_review', fields: ['risk_level'], approvals: { min: 2, four_eyes: true } });
    expect(model.retentionYears).toBe(10);
  });

  it('reads and writes links to another type', () => {
    expect(modelOf(company).fields[2]).toMatchObject({ type: 'list', items: { type: 'entity', entity_type: 'person' } });
    const linked = patchAt(setFieldType(company, ['fields', 0], 'entity'), ['fields', 0], { entity_type: 'person' });
    expect(modelOf(linked).fields[0]).toMatchObject({ type: 'entity', entity_type: 'person', min_length: undefined });
    expect(modelOf(setFieldType(linked, ['fields', 0], 'string')).fields[0].entity_type).toBeUndefined();
    expect(sampleEntity(modelOf(linked))).toMatchObject({ data: { name: { type: 'person', version: 1 }, owners: [{ type: 'person' }] } });
  });

  it('reports the line of a syntax error, and a structure it cannot show', () => {
    expect(readEntityType('version: abada.io/v1\nfields:\n  - { name: a\n')).toMatchObject({ line: expect.any(Number), error: expect.any(String) });
    expect(readEntityType('kind: EntityType\nfields: nope\n')).toEqual({ error: '"fields" must be a list', line: 1 });
    expect(readEntityType('just text').error).toContain('YAML mapping');
  });
});

describe('editing keeps the rest of the YAML', () => {
  const source = '# Owned by compliance\nversion: abada.io/v1\nkind: EntityType\nmetadata: { key: a, name: A }\nbusiness_key: { template: "A-${seq:4}" }\n'
    + 'fields:\n  # the legal name\n  - { name: full_name, type: string, classification: pii, required: true, description: "As written on the identity document" }\n  - { name: note, type: string }\n';

  it('keeps comments and one-line fields', () => {
    const next = patchAt(source, ['fields', 1], { label: 'Note' });
    expect(next).toContain('# Owned by compliance');
    expect(next).toContain('  # the legal name\n  - { name: full_name, type: string, classification: pii, required: true, description: "As written on the identity document" }\n');
    expect(next).toContain('- { name: note, type: string, label: Note }');
  });

  it('changes only the lines it touches, aligned columns included', () => {
    const changed = (next: string) => next.split('\n').filter((line) => !kyc.split('\n').includes(line));
    expect(changed(patchAt(kyc, ['fields', 4], { required: true }))).toEqual(['  - { name: status, type: string, enum: [ active, closed ], required: true }']);
    expect(changed(addField(kyc, modelOf(kyc), ['fields'], 'date', 3).source)).toEqual(['  - { name: date, type: date }']);
    expect(changed(removeField(kyc, modelOf(kyc), ['fields', 5]))).toEqual([]);
    expect(changed(moveField(kyc, ['fields', 0], 4).source)).toEqual([]);
  });

  it('removes an entry that is emptied, and the parents it leaves empty', () => {
    const with_ = patchAt(source, ['change', 'defaults', 'approvals'], { min: 2 });
    expect(modelOf(with_).approvals.min).toBe(2);
    expect(patchAt(with_, ['change', 'defaults', 'approvals'], { min: undefined })).not.toContain('change');
    expect(patchMetadata(source, { name: '' })).toContain('name: ""');
  });

  it('quotes a text the engine would read as another type', () => {
    const next = patchAt(source, ['fields', 1], { enum: ['yes', 'no', '1_000', '12', 'open'] });
    expect(next).toContain('enum: [ "yes", "no", "1_000", "12", open ]');
  });
});

describe('fields', () => {
  it('adds a field in the style of its neighbours, with a free name', () => {
    const first = addField(kyc, modelOf(kyc), ['fields'], 'enum', 1);
    expect(first.path).toEqual(['fields', 1]);
    expect(first.source).toContain('- { name: enum, type: enum, enum: [ option_1, option_2 ] }');
    const second = addField(first.source, modelOf(first.source), ['fields'], 'enum');
    expect(modelOf(second.source).fields.at(-1)?.name).toBe('enum_2');
  });

  it('adds and removes sub-fields, never leaving an empty list', () => {
    const base = addField(newEntityTypeSource(), modelOf(newEntityTypeSource()), ['fields'], 'object');
    const child = addField(base.source, modelOf(base.source), [...base.path, 'fields'], 'date');
    expect(modelOf(child.source).fields[1].fields[0]).toMatchObject({ name: 'date', type: 'date' });
    expect(modelOf(child.source).fields[1].fields).toHaveLength(1);
    expect(removeField(child.source, modelOf(child.source), child.path)).toBe(base.source);
  });

  it('moves a field among its neighbours', () => {
    const moved = moveField(kyc, ['fields', 0], 2);
    expect(moved.path).toEqual(['fields', 2]);
    expect(modelOf(moved.source).fields.slice(0, 3).map((field) => field.name)).toEqual(['address', 'country', 'full_name']);
    expect(moveField(kyc, ['fields', 0], 0).source).toBe(kyc);
  });

  it('renames a field in the business key and the change processes too', () => {
    const model = modelOf(renameField(kyc, modelOf(kyc), ['fields', 2], 'nation'));
    expect(model.fields[2].name).toBe('nation');
    expect(model.template).toBe('KYC-${nation}-${seq:6}');
    expect(model.processes[0].fields).toEqual(['address', 'nation']);
  });

  it('leaves top-level references alone when a sub-field is renamed', () => {
    const model = modelOf(renameField(kyc, modelOf(kyc), ['fields', 1, 'fields', 0], 'country'));
    expect(model.template).toBe('KYC-${country}-${seq:6}');
  });

  it('takes a removed field out of the change processes', () => {
    expect(modelOf(removeField(kyc, modelOf(kyc), ['fields', 1])).processes[0].fields).toEqual(['country']);
  });

  it('drops the constraints a new type cannot carry', () => {
    const field = modelOf(setFieldType(kyc, ['fields', 2], 'number')).fields[2];
    expect(field.type).toBe('number');
    expect(field.pattern).toBeUndefined();
    expect(modelOf(setFieldType(kyc, ['fields', 2], 'list')).fields[2].items?.type).toBe('string');
    expect(modelOf(setFieldType(kyc, ['fields', 4], 'enum')).fields[4].enum).toEqual(['active', 'closed']);
  });
});

describe('business key and change processes', () => {
  it('splits and rebuilds a template', () => {
    const template = 'KYC-${country}/${seq:6}';
    expect(keyParts(template)).toEqual([{ kind: 'text', text: 'KYC-' }, { kind: 'field', field: 'country' }, { kind: 'text', text: '/' }, { kind: 'seq', digits: 6 }]);
    expect(keyTemplate(keyParts(template))).toBe(template);
    expect(keyTemplate(keyParts('A-${Bad Name}'))).toBe('A-${Bad Name}');
  });

  it('holds one of a template or a start input', () => {
    const model = modelOf(setBusinessKey(kyc, { from_start_input: 'case_ref' }));
    expect(model.template).toBeUndefined();
    expect(model.fromStartInput).toBe('case_ref');
  });

  it('adds, ticks and removes a change process', () => {
    const start = newEntityTypeSource();
    const added = addChangeProcess(start, 'fix_title');
    const ticked = toggleProcessField(added, modelOf(added), 0, 'title');
    expect(modelOf(ticked).processes).toEqual([{ key: 'fix_title', fields: ['title'] }]);
    expect(removeChangeProcess(ticked, 0)).toBe(start);
  });
});

describe('engine issues', () => {
  it('finds the line of a pointer, or the nearest place that exists', () => {
    const line = (pointer: string) => kyc.split('\n')[pointerLine(kyc, pointer)];
    expect(line('/business_key/template')).toContain('template:');
    expect(line('/fields/3/enum/1')).toContain('risk_level');
    expect(line('/fields/1/fields/1/name')).toContain('city');
    expect(line('/fields/1/nothing')).toContain('address');
    expect(pointerLine(kyc, '/')).toBe(0);
  });
});

describe('samples', () => {
  it('shows a likely business key', () => {
    expect(sampleKey(modelOf(kyc))).toBe('KYC-CD-000142');
    expect(sampleKey(modelOf(newEntityTypeSource()))).toBe('ENT-000142');
  });

  it('follows a pattern it understands and gives up on the rest', () => {
    expect(sampleForPattern('^\\d{4}-[a-z]+$')).toBe('1111-a');
    expect(sampleForPattern('^(a|b)$')).toBeNull();
    expect(sampleForPattern('[')).toBeNull();
  });

  it('holds what a sealed version holds, personal data encrypted', () => {
    const sample = sampleEntity(modelOf(kyc), 'kyc_onboarding');
    expect(sample.data).toMatchObject({ full_name: { $pii: '(encrypted)' }, country: 'CD', risk_level: 'low', owners: ['Owners'] });
    expect(sample.system.process_key).toBe('kyc_onboarding');
    expect(sample.provenance.country.expression).toBe('${country}');
  });
});

describe('types used by deployed processes', () => {
  const definition = (version: number, mapping: string) => ({
    id: 'kyc', name: 'KYC', version, deploymentId: `d${version}`, schemaType: 'APL_NATIVE' as const,
    bpmnXml: `metadata: { key: kyc, entity: { type: customer_kyc, mode: create, mapping: { ${mapping} } } }`,
  });

  it('reads the current version of each process', () => {
    const uses = usesOfType([definition(1, 'status: "${s}"'), definition(2, 'country: "${c}"')], 'customer_kyc');
    expect(uses).toEqual([{ processKey: 'kyc', name: 'KYC', version: 2, fields: ['country'] }]);
    expect(usesOfType([definition(1, '')], 'other')).toEqual([]);
  });

  it('counts the steps that create an entity on the way', () => {
    const creator = { ...definition(1, ''), createdEntityFields: { person: ['full_name'] }, bpmnXml: `
metadata: { key: kyc, entity: { type: company, mapping: { owners: "\${owners}" } } }
flow: { nodes: [{ id: a, type: entity-create, entity_type: person, mapping: { nationality: "\${n}" } }] }` };
    expect(usesOfType([creator], 'person')).toEqual([{ processKey: 'kyc', name: 'KYC', version: 1, fields: ['full_name'] }]);
    expect(usesOfType([{ ...creator, createdEntityFields: undefined }], 'person')[0].fields).toEqual(['nationality']);
    expect(usesOfType([creator], 'company')[0].fields).toEqual(['owners']);
  });

  it('leaves out a process that only reads entities of the type', () => {
    const reader = { ...definition(1, ''), bpmnXml:
      'metadata: { key: kyc, entity: { type: customer_kyc, mode: read, result_variable: customer } }' };
    expect(usesOfType([reader], 'customer_kyc')).toEqual([]);
  });

  it('does not ask a process that changes the entity to fill its required fields', () => {
    const changer = { ...definition(1, ''), bpmnXml:
      'metadata: { key: kyc, entity: { type: customer_kyc, mode: change, result_variable: c, mapping: { country: "${c}" } } }' };
    const uses = usesOfType([changer], 'customer_kyc');
    expect(uses.map((use) => use.fields)).toEqual([['country']]);
    const saved = modelOf(kyc);
    const required = modelOf(patchAt(kyc, ['fields', 4], { required: true }));
    expect(breakingChanges(saved, required, uses)).toEqual([]);
  });

  it('lists what stops the next deployment', () => {
    const saved = modelOf(kyc);
    const uses = usesOfType([definition(1, 'country: "${c}", risk_level: "${r}", full_name: "${n}"')], 'customer_kyc');
    expect(breakingChanges(saved, saved, uses)).toEqual([]);
    const draft = modelOf(patchAt(setFieldType(renameField(kyc, saved, ['fields', 2], 'nation'), ['fields', 3], 'number'), ['fields', 4], { required: true }));
    expect(breakingChanges(saved, draft, uses).map((change) => change.message)).toEqual([
      '"country" was removed or renamed', '"risk_level" changed from enum to number',
      '"nation" is now required and not mapped', '"status" is now required and not mapped']);
  });
});

it('makes a type key from a name', () => {
  expect(entityKeyOf('Dossier client n° 2')).toBe('dossier_client_n_2');
  expect(entityKeyOf('Été')).toBe('ete');
});
