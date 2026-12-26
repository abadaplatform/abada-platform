import React, { act } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { DraftEntityFieldDTO, InstanceEntityDTO } from '@/api/engine';
import { buttons, render } from '@/test/render';
import { InstanceEntityPanel } from './InstanceEntityPanel';

const api = vi.hoisted(() => ({ getEntityVersion: vi.fn(), verifyEntity: vi.fn() }));
vi.mock('@/api/engine', () => ({ EngineAPI: api }));

const settle = () => act(async () => { await Promise.resolve(); await Promise.resolve(); });

const field = (patch: Partial<DraftEntityFieldDTO>): DraftEntityFieldDTO => ({
  name: 'country', type: 'string', label: null, required: true, classification: null, expression: '${country}',
  state: 'READY', blocking: false, value: 'CD', problem: null, ...patch,
});
const entity = (patch: Partial<InstanceEntityDTO>): InstanceEntityDTO => ({
  state: 'DRAFT', typeKey: 'customer_file', typeVersion: 1, businessKey: 'CF-CD-######', entity: null, fields: [], ...patch,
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
      .toContain('This process does not create an entity');
    expect(render(<InstanceEntityPanel projectId="p" entity={entity({ state: 'NOT_CREATED' })} />).textContent)
      .toContain('No customer_file entity was created');
    expect(render(<InstanceEntityPanel projectId="p" entity={null} error="Engine unreachable" />).textContent)
      .toContain('Engine unreachable');
  });
});
