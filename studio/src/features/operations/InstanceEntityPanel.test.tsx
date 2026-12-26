import React, { act } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { DraftEntityFieldDTO, InstanceEntityDTO } from '@/api/engine';
import type { WorkflowNode } from '@/types';
import { buttons, click, render } from '@/test/render';
import { entityChange } from '@/test/entityChange';
import { InstanceEntityPanel } from './InstanceEntityPanel';

const api = vi.hoisted(() => ({ getEntityVersion: vi.fn(), verifyEntity: vi.fn() }));
vi.mock('@/api/engine', () => ({ EngineAPI: api }));

const settle = () => act(async () => { await Promise.resolve(); await Promise.resolve(); });

const field = (patch: Partial<DraftEntityFieldDTO>): DraftEntityFieldDTO => ({
  name: 'country', type: 'string', label: null, required: true, classification: null, expression: '${country}',
  state: 'READY', blocking: false, value: 'CD', problem: null, ...patch,
});
const entity = (patch: Partial<InstanceEntityDTO>): InstanceEntityDTO => ({
  state: 'DRAFT', typeKey: 'customer_file', typeVersion: 1, businessKey: 'CF-CD-######', entity: null, fields: [], attached: [], ...patch,
});
const rows = (container: Element) => [...container.querySelectorAll('tbody tr')].map((row) => row.textContent ?? '');

afterEach(() => { vi.clearAllMocks(); document.body.innerHTML = ''; });

describe('entity of an instance', () => {
  it('shows a draft filling in, clearly not signed, with no Verify', () => {
    const container = render(<InstanceEntityPanel projectId="p" entity={entity({ fields: [
      field({}),
      field({ name: 'full_name', value: { $pii: null } }),
      field({ name: 'decision', state: 'WAITING', blocking: true, value: null, problem: 'undefined variable(s) [review_outcome]' }),
      field({ name: 'note', required: false, state: 'WAITING', value: null }),
    ] })} />);
    expect(container.textContent).toContain('Draft');
    expect(container.textContent).toContain('Not signed yet');
    expect(container.textContent).toContain('2 of 4 fields ready');
    expect(container.textContent).toContain('CF-CD-###### (numbered when sealed)');
    expect(rows(container)[0]).toContain('CD');
    expect(rows(container)[1]).toContain('hidden');
    expect(rows(container)[2]).toContain('Waiting for a value');
    expect(rows(container)[3]).toContain('No value (optional)');
    expect(buttons(container)).toHaveLength(0);
    expect(api.getEntityVersion).not.toHaveBeenCalled();
  });

  it('shows the change an instance proposes to an existing entity', () => {
    const container = render(<InstanceEntityPanel projectId="p" entity={entity({ state: 'NONE', change: entityChange(),
      attached: [{ entityId: 'e1', typeKey: 'customer_file', businessKey: 'CF-CD-000001', version: 1, headVersion: 1,
        activityId: null, attachedAt: '2026-12-26T10:00:00Z' }] })} />);
    expect(container.querySelector('[aria-label="Entity change"]')?.textContent).toContain('New sanctions list');
    expect(container.textContent).toContain('Version it started from');
    expect(container.textContent).not.toContain('does not create or read an entity');
  });

  it('warns about a value that would block the end of the process', () => {
    const container = render(<InstanceEntityPanel projectId="p" entity={entity({ fields: [
      field({ state: 'INVALID', blocking: true, value: 'Congo', problem: 'country: does not match ^[A-Z]{2}$' }),
    ] })} />);
    expect(container.querySelector('[role="status"]')?.textContent).toContain('cannot end until it is corrected');
    expect(rows(container)[0]).toContain('Congo');
    expect(rows(container)[0]).toContain('does not match');
  });

  it('shows the sealed entity once the instance completed', async () => {
    api.getEntityVersion.mockResolvedValue({
      entityId: 'e1', version: 1, typeKey: 'customer_file', typeVersion: 1, keyId: 'key-1', chainSha256: 'chain-abc',
      committedBy: 'alice', content: { data: { country: 'CD' }, system: {}, provenance: { country: { expression: '${country}' } } },
    });
    const container = render(<InstanceEntityPanel projectId="p" entity={entity({
      state: 'SEALED', businessKey: 'CF-CD-000001', entity: {
        id: 'e1', projectId: 'p', typeKey: 'customer_file', businessKey: 'CF-CD-000001', status: 'ACTIVE',
        headVersion: 1, createdByInstanceId: 'i', createdAt: '', updatedAt: '' },
    })} />);
    await settle();
    expect(api.getEntityVersion).toHaveBeenCalledWith('p', 'e1', 1);
    expect(container.textContent).toContain('Sealed');
    expect(container.textContent).toContain('CF-CD-000001');
    expect(rows(container)[0]).toContain('CD');
    // Already on its instance: Verify only.
    const labels = buttons(container).map((button) => button.textContent?.trim());
    expect(labels).toContain('Verify');
    expect(labels).not.toContain('Open instance');
  });

  it('explains why there is no entity', () => {
    expect(render(<InstanceEntityPanel projectId="p" entity={entity({ state: 'NONE', typeKey: null })} />).textContent)
      .toContain('This process does not create or read an entity');
    expect(render(<InstanceEntityPanel projectId="p" entity={entity({ state: 'NOT_CREATED' })} />).textContent)
      .toContain('No customer_file entity was created');
    expect(render(<InstanceEntityPanel projectId="p" entity={null} error="Engine unreachable" />).textContent)
      .toContain('Engine unreachable');
  });

  it('announces the entity steps still to come, until the instance runs them', () => {
    const step = { description: '', x: 0, y: 0, connections: [] };
    const nodes = [
      { ...step, id: 'load', type: 'entity-attach', title: 'Load the file', entityAttachConfig: { entityType: 'customer_file', key: '${ref}', resultVariable: 'file' } },
      { ...step, id: 'make_owner', type: 'entity-create', title: 'Sign the owner', entityCreateConfig: { entityType: 'person', resultVariable: 'owner' } },
      { ...step, id: 'make_company', type: 'entity-create', title: 'Sign the company', entityCreateConfig: { entityType: 'company', resultVariable: 'company' } },
    ] as unknown as WorkflowNode[];
    const ahead = (container: Element) =>
      [...container.querySelectorAll('[aria-label="Entity steps not reached"] li')].map((item) => item.textContent);
    const none = entity({ state: 'NONE', typeKey: null });

    const waiting = render(<InstanceEntityPanel projectId="p" entity={none} nodes={nodes} />);
    expect(waiting.textContent).not.toContain('does not create or read an entity');
    expect(waiting.textContent).toContain('Steps to come');
    expect(ahead(waiting)).toEqual(['Reads customer_file at step Load the file',
      'Creates person at step Sign the owner', 'Creates company at step Sign the company']);

    const made = { entityId: 'e1', typeKey: 'person', businessKey: 'PER-000001', version: 1, headVersion: 1,
      activityId: 'make_owner', attachedAt: '2026-12-26T10:00:00Z' };
    const halfway = render(<InstanceEntityPanel projectId="p" entity={{ ...none, created: [made] }} nodes={nodes} />);
    expect(halfway.textContent).toContain('Created on the way');
    expect(ahead(halfway)).toHaveLength(2);

    const refused = render(<InstanceEntityPanel projectId="p" entity={none} nodes={nodes} ended />);
    expect(refused.textContent).toContain('Steps not reached');
    expect(refused.textContent).toContain('ended without running these steps');
  });

  it('shows what the instance read, at the version it read, and that a newer one exists', async () => {
    api.getEntityVersion.mockResolvedValue({ typeVersion: 1, committedBy: 'nadia', content: { data: { country: 'CD' } } });
    const read = { entityId: 'e1', typeKey: 'customer_file', businessKey: 'CF-CD-000001', version: 1, headVersion: 2,
      activityId: 'load_kyc', attachedAt: '2026-12-26T10:00:00Z' };
    const container = render(<InstanceEntityPanel projectId="p" entity={entity({ state: 'NONE', typeKey: null,
      attached: [read, { ...read, entityId: 'e2', headVersion: 1, activityId: null }] })} />);
    expect(container.textContent).not.toContain('does not create or read');
    const [first, second] = [...container.querySelectorAll('li')].map((item) => item.textContent);
    expect(first).toContain('Version 1');
    expect(first).toContain('Read by step load_kyc');
    expect(first).toContain('now at version 2');
    expect(second).toContain('Attached when the instance started');
    expect(second).not.toContain('now at version');
    click(buttons(container)[0]);
    await settle();
    expect(api.getEntityVersion).toHaveBeenCalledWith('p', 'e1', 1);
    expect(rows(container)[0]).toContain('CD');
  });

  it('shows the entity it creates next to the ones it read', () => {
    const container = render(<InstanceEntityPanel projectId="p" entity={entity({ fields: [field({})], attached: [{
      entityId: 'e1', typeKey: 'customer_file', businessKey: 'CF-CD-000001', version: 1, headVersion: 1,
      activityId: 'load', attachedAt: '2026-12-26T10:00:00Z' }] })} />);
    expect(container.textContent).toContain('Draft');
    expect(container.textContent).toContain('Attached, read only');
  });
});
