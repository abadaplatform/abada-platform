import React, { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { newEntityTypeSource, readEntityType } from '@/lib/entity/entityTypeModel';

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const validate = vi.fn();
const definitions = vi.fn();
vi.mock('@/api/apl', () => ({ AplAPI: { validate } }));
vi.mock('@/api/engine', () => ({ EngineAPI: { getProcessDefinitions: definitions } }));
vi.mock('@/api/projects', () => ({ ProjectAPI: {
  tree: vi.fn(async () => [{ id: 'r2', kind: 'RESOURCE', status: 'ENTITY_TYPE', name: 'person.entity.yaml' }]),
  getResource: vi.fn(async () => ({ contentBase64: btoa('metadata: { key: person, name: Person }\nfields: []\n') })),
  documents: vi.fn(async () => [{ processKey: 'fix_file', name: 'Fix a file', status: 'ACTIVE' }]) } }));

const { EntityTypeEditor } = await import('./EntityTypeEditor');

const source = `version: abada.io/v1
kind: EntityType
metadata: { key: customer_file, name: Customer file }
business_key: { template: "CF-\${country}-\${seq:4}" }
fields:
  - { name: country, type: string, required: true, pattern: "^[A-Z]{2}$" }  # ISO code
  - { name: income, type: number }
`;

let unmount = () => {};
const open = async (props: Partial<React.ComponentProps<typeof EntityTypeEditor>> = {}) => {
  const container = document.createElement('div');
  document.body.appendChild(container);
  const root = createRoot(container);
  unmount = () => act(() => root.unmount());
  const onSave = vi.fn(async () => undefined);
  const onClose = vi.fn();
  await act(async () => {
    root.render(<EntityTypeEditor projectId="p1" resourceId="r1" initialSource={source} location="customer_file.entity.yaml"
      onSave={onSave} onClose={onClose} {...props} />);
  });
  return { onSave, onClose };
};
const button = (label: string) => [...document.body.querySelectorAll('button')]
  .find((candidate) => candidate.getAttribute('aria-label') === label || candidate.textContent?.trim() === label) as HTMLButtonElement;
const press = async (label: string) => { await act(async () => { button(label).click(); }); };
const field = <T extends HTMLElement>(selector: string) => document.body.querySelector(selector) as T;
const row = (path: string) => field(`[data-entity-field="${path}"]`);
const write = (element: HTMLElement, value: string) => act(() => {
  const prototype = element instanceof HTMLTextAreaElement ? HTMLTextAreaElement : element instanceof HTMLSelectElement ? HTMLSelectElement : HTMLInputElement;
  Object.getOwnPropertyDescriptor(prototype.prototype, 'value')!.set!.call(element, value);
  element.dispatchEvent(new Event(element instanceof HTMLSelectElement ? 'change' : 'input', { bubbles: true }));
});
const key = (target: EventTarget, init: KeyboardEventInit) => act(() => {
  target.dispatchEvent(new KeyboardEvent('keydown', { bubbles: true, cancelable: true, ...init }));
});
const code = () => field<HTMLTextAreaElement>('[aria-label="Entity Type YAML"]');

beforeEach(() => {
  window.innerWidth = 1440;
  validate.mockResolvedValue({ valid: true, issues: [] });
  definitions.mockResolvedValue([]);
});
afterEach(() => { unmount(); document.body.innerHTML = ''; vi.useRealTimers(); vi.clearAllMocks(); });

describe('EntityTypeEditor', () => {
  it('shows design and code side by side on a wide screen, design alone on a narrow one', async () => {
    await open();
    expect(row('fields.0')).not.toBeNull();
    expect(code()).not.toBeNull();
    unmount();
    window.innerWidth = 900;
    await open();
    expect(row('fields.0')).not.toBeNull();
    expect(code()).toBeNull();
  });

  it('writes a graphical change into the YAML, comments kept, and undoes it', async () => {
    await open();
    await press('◐Yes / no');
    expect(code().value).toContain('{ name: boolean, type: boolean }');
    expect(code().value).toContain('# ISO code');
    key(document.body, { key: 'z', metaKey: true });
    expect(code().value).toBe(source);
  });

  it('shows a YAML edit in the design, and waits on text that does not parse without losing it', async () => {
    await open();
    write(code(), source.replace('name: income', 'name: revenue'));
    expect(row('fields.1').textContent).toContain('revenue');
    const half = `${code().value}  - { name: `;
    write(code(), half);
    expect(code().value).toBe(half);
    expect(row('fields.1').textContent).toContain('revenue');
    expect(document.body.textContent).toContain('the design shows the last version that did');
    expect(field('[aria-label="Field types"]').hasAttribute('inert')).toBe(true);
  });

  it('links a field, or the items of a list, to an entity type of the project', async () => {
    await open();
    await press('→Entity link');
    const target = () => field<HTMLSelectElement>('#entity-field-target');
    expect([...target().options].map((option) => option.value)).toEqual(['', 'person', 'customer_file']);
    write(target(), 'person');
    expect(code().value).toContain('{ name: entity, type: entity, entity_type: person }');
    write(field('#entity-field-type'), 'list');
    expect(code().value).not.toContain('entity_type');
    write(field('#entity-item-type'), 'entity');
    write(field('#entity-item-target'), 'person');
    expect(readEntityType(code().value).model!.fields[2].items).toMatchObject({ type: 'entity', entity_type: 'person' });
  });

  it('undoes from inside the YAML pane with the same history', async () => {
    await open();
    await press('◐Yes / no');
    key(code(), { key: 'z', ctrlKey: true });
    expect(code().value).toBe(source);
  });

  it('renames a field once, on Enter, with the business key following', async () => {
    await open();
    act(() => row('fields.0').click());
    const name = field<HTMLInputElement>('#entity-field-name');
    write(name, 'nation');
    expect(code().value).toBe(source);
    key(name, { key: 'Enter' });
    expect(code().value).toContain('CF-${nation}-${seq:4}');
  });

  it('reorders with the arrows and removes with Delete', async () => {
    await open();
    act(() => row('fields.1').click());
    key(row('fields.1'), { key: 'ArrowUp' });
    expect(readEntityType(code().value).model?.fields.map((each) => each.name)).toEqual(['income', 'country']);
    key(row('fields.0'), { key: 'Delete' });
    expect(readEntityType(code().value).model?.fields.map((each) => each.name)).toEqual(['country']);
  });

  it('asks before removing a field a deployed process maps, and says which', async () => {
    definitions.mockResolvedValue([{ id: 'open_file', name: 'Open a file', version: 3, schemaType: 'APL_NATIVE',
      bpmnXml: 'metadata: { entity: { type: customer_file, mapping: { income: "${income}" } } }' }]);
    await open();
    act(() => row('fields.1').click());
    await press('Remove field (Delete)');
    expect(field('[role="alertdialog"]').textContent).toContain('Open a file (v3)');
    await press('Leave it');
    expect(code().value).toBe(source);
    await press('Remove field (Delete)');
    await press('Change it');
    expect(code().value).not.toContain('income');
    expect(document.body.textContent).toContain('To update before deploying again: Open a file (v3): "income" was removed or renamed');
  });

  it('puts an engine issue on its line and its field, and does not save until it is fixed', async () => {
    vi.useFakeTimers();
    validate.mockResolvedValue({ valid: false, issues: [{ code: 'ABADA-ENTITY-002', severity: 'ERROR', path: '/fields/1/pattern', message: 'pattern applies to string fields only' }] });
    const { onSave } = await open();
    await act(async () => { await vi.advanceTimersByTimeAsync(600); });
    expect(validate).toHaveBeenCalledWith(source, { projectId: 'p1', resourceId: 'r1' });
    expect(field('[data-line-problem="7"]').textContent).toBe('pattern applies to string fields only');
    expect(row('fields.1').querySelector('[aria-label="Has a problem"]')).not.toBeNull();
    await press('Save type');
    expect(onSave).not.toHaveBeenCalled();
    expect(document.body.textContent).toContain('Not saved: one problem has to be fixed first.');
  });

  it('stays open with the reason when the engine refuses the save', async () => {
    const onSave = vi.fn(async () => { throw new Error('409 changed by someone else'); });
    await open({ onSave });
    await press('Save type');
    expect(onSave).toHaveBeenCalledWith(source, 'customer_file');
    expect(document.body.textContent).toContain('Not saved: 409 changed by someone else');
    expect(button('Save type').disabled).toBe(false);
  });

  it('limits a change process of the project to ticked fields', async () => {
    await open();
    write(field('[aria-label="Add a change process"]'), 'fix_file');
    const box = field('[data-change-process="fix_file"]');
    expect(box.textContent).toContain('Fix a file');
    expect(box.textContent).toContain('Tick at least one field.');
    act(() => (box.querySelectorAll('input[type="checkbox"]')[1] as HTMLInputElement).click());
    expect(readEntityType(code().value).model?.processes).toEqual([{ key: 'fix_file', fields: ['income'] }]);
  });

  it('names a new type: its key follows the name until edited', async () => {
    await open({ initialSource: newEntityTypeSource(), resourceId: undefined });
    write(field('[aria-label="Entity Type name"]'), 'Loan file');
    expect(readEntityType(code().value).model?.key).toBe('loan_file');
    write(field('#entity-type-key'), 'loan');
    write(field('[aria-label="Entity Type name"]'), 'Loan request');
    expect(readEntityType(code().value).model?.key).toBe('loan');
  });

  it('previews the sealed entity', async () => {
    await open();
    await press('Preview');
    expect(document.body.textContent).toContain('CF-CD-0142');
  });

  it('guards unsaved changes on Esc', async () => {
    const { onClose } = await open();
    await press('▦Date');
    key(document.body, { key: 'Escape' });
    expect(onClose).not.toHaveBeenCalled();
    await press('Discard changes');
    expect(onClose).toHaveBeenCalledTimes(1);
  });
});
