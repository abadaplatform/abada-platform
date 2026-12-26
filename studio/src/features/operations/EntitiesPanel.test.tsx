import React, { act } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { EntitySummaryDTO, EntityVersionDTO } from '@/api/engine';
import { buttons, byLabel, click, render, type } from '@/test/render';
import { EntitiesPanel } from './EntitiesPanel';

const api = vi.hoisted(() => ({
  getEntities: vi.fn(), getEntityVersion: vi.fn(), verifyEntity: vi.fn(), getEntityDiff: vi.fn(),
  getEntityChanges: vi.fn(async () => []), getChangeProcesses: vi.fn(async () => []),
}));
vi.mock('@/api/engine', () => ({ EngineAPI: api }));

const settle = () => act(async () => { await Promise.resolve(); await Promise.resolve(); await Promise.resolve(); });
const button = (container: Element, label: string) =>
  buttons(container).find((item) => item.textContent?.trim().includes(label));

const entity = (patch: Partial<EntitySummaryDTO>): EntitySummaryDTO => ({
  id: 'e1', projectId: 'p', typeKey: 'loan_file', businessKey: 'LN-2026-001', status: 'ACTIVE', headVersion: 1,
  createdByInstanceId: 'inst-1', createdAt: '2026-12-07T10:00:00Z', updatedAt: '2026-12-07T10:00:00Z', ...patch,
});

const sealed: EntityVersionDTO = {
  entityId: 'e1', version: 1, typeKey: 'loan_file', typeVersion: 2,
  content: {
    format: 'abada.entity/v1', entity: { type: 'loan_file', business_key: 'LN-2026-001' },
    data: { amount: 12000, applicant_name: { $pii: 'v1:abc' } },
    system: { process_key: 'loan', process_version: 3, instance_id: 'inst-1', started_by: 'alice' },
    provenance: {
      amount: { source: 'variables', expression: 'request.amount', instance_id: 'inst-1' },
      applicant_name: { source: 'variables', expression: 'applicant.name', instance_id: 'inst-1' },
    },
  },
  contentSha256: 'c', prevChainSha256: null, chainSha256: 'chain-abc', signature: 's', keyId: 'key-1',
  sourceInstanceId: 'inst-1', committedBy: 'alice', committedAt: '2026-12-07T10:00:00Z',
} as EntityVersionDTO;

afterEach(() => { vi.clearAllMocks(); document.body.innerHTML = ''; });

const mount = async (onOpenInstance = vi.fn()) => {
  api.getEntities.mockResolvedValue([
    entity({}),
    entity({ id: 'e2', typeKey: 'customer', businessKey: 'CUST-42', createdByInstanceId: null }),
  ]);
  const container = render(<EntitiesPanel projectId="p" onOpenInstance={onOpenInstance} />);
  await settle();
  return container;
};

describe('entities panel', () => {
  it('lists entities and filters them by type and business key', async () => {
    const container = await mount();
    const list = byLabel<HTMLUListElement>(container, 'Entities');
    expect(api.getEntities).toHaveBeenCalledWith('p');
    expect(list.textContent).toContain('LN-2026-001');
    expect(list.textContent).toContain('CUST-42');

    type(byLabel<HTMLSelectElement>(container, 'Entity type'), 'customer');
    expect(list.textContent).not.toContain('LN-2026-001');
    expect(list.textContent).toContain('CUST-42');

    type(byLabel<HTMLSelectElement>(container, 'Entity type'), 'ALL');
    type(byLabel<HTMLInputElement>(container, 'Search business keys'), 'ln-2026');
    expect(list.textContent).toContain('LN-2026-001');
    expect(list.textContent).not.toContain('CUST-42');

    type(byLabel<HTMLInputElement>(container, 'Search business keys'), 'nothing');
    expect(list.textContent).toContain('No entity matches.');
  });

  it('explains how entities appear when there is none', async () => {
    api.getEntities.mockResolvedValue([]);
    const container = render(<EntitiesPanel projectId="p" />);
    await settle();
    expect(container.textContent).toContain('No sealed entity yet.');
  });

  it('shows what an approved change did and lets the reader go back to an earlier version', async () => {
    api.getEntityVersion.mockImplementation(async (_project: string, _id: string, version: number) => (version === 1 ? sealed : {
      ...sealed, version: 2, sourceInstanceId: 'inst-2',
      content: { ...sealed.content, data: { amount: 9000 }, change: { request_id: 'c1', base_version: 1,
        process: 'loan_change', reason: 'Lower amount', requested_by: 'alice', fields: ['amount'],
        approved_by: [{ user: 'bob', activity: 'review', at: '2026-12-26T10:00:00Z' }] } },
    }));
    api.getEntityDiff.mockResolvedValue({ from: 1, to: 2, changes: [
      { name: 'amount', label: null, classification: null, before: 12000, after: 9000 }] });
    api.getEntities.mockResolvedValue([entity({ headVersion: 2 })]);
    const openInstance = vi.fn();
    const container = render(<EntitiesPanel projectId="p" onOpenInstance={openInstance} />);
    await settle();
    click(button(container, 'LN-2026-001')!);
    await settle();
    const changed = byLabel<HTMLElement>(container, 'What changed');
    expect(api.getEntityDiff).toHaveBeenCalledWith('p', 'e1', 1, 2);
    expect(changed.textContent).toContain('Lower amount');
    expect(changed.textContent).toContain('12000');
    expect(changed.textContent).toContain('9000');
    expect(changed.textContent).toContain('Approved by bob');
    click(button(changed, 'open its instance')!);
    expect(openInstance).toHaveBeenCalledWith('inst-2');

    type(byLabel<HTMLSelectElement>(container, 'Entity version'), '1');
    await settle();
    expect(container.querySelector('[aria-label="What changed"]')).toBeNull();
    expect(byLabel<HTMLElement>(container, 'Entity').textContent).toContain('version 1 of 2');
  });

  it('shows the data, where each field came from, encrypted pii and opens the instance', async () => {
    api.getEntityVersion.mockResolvedValue(sealed);
    const openInstance = vi.fn();
    const container = await mount(openInstance);
    click(button(container, 'LN-2026-001')!);
    await settle();

    expect(api.getEntityVersion).toHaveBeenCalledWith('p', 'e1', 1);
    const detail = byLabel<HTMLElement>(container, 'Entity');
    const rows = [...detail.querySelectorAll('tbody tr')].map((row) => row.textContent ?? '');
    expect(rows[0]).toContain('amount');
    expect(rows[0]).toContain('12000');
    expect(rows[0]).toContain('request.amount');
    expect(rows[1]).toContain('applicant_name');
    expect(rows[1]).toContain('encrypted');
    expect(rows[1]).not.toContain('v1:abc');
    expect(detail.textContent).toContain('type v2');
    expect(detail.textContent).toContain('chain-abc');
    expect(detail.textContent).toContain('key-1');

    click(button(detail, 'Open instance')!);
    expect(openInstance).toHaveBeenCalledWith('inst-1');
  });

  it('reports the integrity check', async () => {
    api.getEntityVersion.mockResolvedValue(sealed);
    api.verifyEntity.mockResolvedValueOnce({ entityId: 'e1', valid: true, headVersion: 1, versions: [], problems: [] });
    const container = await mount();
    click(button(container, 'LN-2026-001')!);
    await settle();
    click(button(container, 'Verify')!);
    await settle();
    expect(container.querySelector('[role="status"]')?.textContent).toContain('Intact');
    expect(api.verifyEntity).toHaveBeenCalledWith('p', 'e1');

    api.verifyEntity.mockResolvedValueOnce({ entityId: 'e1', valid: false, headVersion: 1, versions: [],
      problems: ['version 1: signature does not match'] });
    click(button(container, 'Verify')!);
    await settle();
    const status = container.querySelector('[role="status"]')?.textContent ?? '';
    expect(status).toContain('Integrity check failed');
    expect(status).toContain('signature does not match');
  });

  it('hides Open instance when the entity has no source instance', async () => {
    api.getEntityVersion.mockResolvedValue({ ...sealed, entityId: 'e2' });
    const container = await mount();
    click(button(container, 'CUST-42')!);
    await settle();
    expect(button(byLabel(container, 'Entity'), 'Open instance')).toBeUndefined();
  });
});
