import React, { act } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { buttons, click, render } from '@/test/render';
import { changeField, entityChange } from '@/test/entityChange';
import { EntityChangeCard } from './EntityChangeCard';
import { EntityChanges } from './EntityChanges';

const api = vi.hoisted(() => ({
  getEntityChanges: vi.fn(), getChangeProcesses: vi.fn(), openEntityChange: vi.fn(), getEntityChange: vi.fn(),
}));
vi.mock('@/api/engine', () => ({ EngineAPI: api }));

const settle = () => act(async () => { for (let i = 0; i < 4; i++) await Promise.resolve(); });
const button = (container: Element, label: string) => buttons(container).find((item) => item.textContent?.includes(label));
const entity = { id: 'e1', headVersion: 1, status: 'ACTIVE' as const, openChangeRequestId: null };

afterEach(() => { vi.clearAllMocks(); document.body.innerHTML = ''; });

describe('entity change card', () => {
  it('compares the values, names who set them and counts the approvals', () => {
    const container = render(<EntityChangeCard change={entityChange()} />);
    const row = container.querySelector('tbody tr')?.textContent ?? '';
    expect(row).toContain('medium');
    expect(row).toContain('high');
    expect(row).toContain('sensitive');
    expect(container.textContent).toContain('asked by alice, values by risk-agent');
    expect(container.textContent).toContain('1 of 2 approvals');
    expect(container.textContent).toContain('New sanctions list');
  });

  it('shows hidden personal data, removed values and problems', () => {
    const container = render(<EntityChangeCard change={entityChange({ fields: [
      changeField({ name: 'address', classification: 'pii', before: { $pii: null }, after: null }),
      changeField({ name: 'country', before: 'CD', after: 'Congo', problem: 'does not match ^[A-Z]{2}$' }),
      changeField({ name: 'status', changed: false }),
    ] })} />);
    const rows = [...container.querySelectorAll('tbody tr')].map((row) => row.textContent ?? '');
    expect(rows).toHaveLength(2);
    expect(rows[0]).toContain('hidden');
    expect(rows[0]).toContain('No value');
    expect(rows[1]).toContain('does not match');
    expect(container.textContent).toContain('Unchanged: status');
  });

  it('says why a change was not applied', () => {
    const container = render(<EntityChangeCard change={entityChange({ status: 'ABANDONED', detail: 'no field changed',
      approvals: [], fields: [changeField({ changed: false })] })} />);
    expect(container.textContent).toContain('Not applied: no field changed.');
    expect(container.textContent).not.toContain('approvals');
  });
});

describe('changes of an entity', () => {
  it('starts the chosen process and points to its instance', async () => {
    api.getEntityChanges.mockResolvedValue([]);
    api.getChangeProcesses.mockResolvedValue([{ key: 'risk_review', name: 'Risk review', fields: ['risk_level'] }]);
    api.openEntityChange.mockResolvedValue({ changeRequestId: 'c1', processInstanceId: 'inst-2' });
    const onOpen = vi.fn();
    const onChanged = vi.fn();
    const container = render(<EntityChanges projectId="p" entity={entity} onOpenInstance={onOpen} onChanged={onChanged} />);
    await settle();
    expect(container.textContent).toContain('No change was asked yet.');
    click(button(container, 'Propose a change')!);
    expect(container.textContent).toContain('Can change: risk_level');
    click(button(container, 'Risk review')!);
    await settle();
    expect(api.openEntityChange).toHaveBeenCalledWith('p', 'e1', 'risk_review');
    expect(onChanged).toHaveBeenCalled();
    click(button(container, 'Open the instance')!);
    expect(onOpen).toHaveBeenCalledWith('inst-2');
  });

  it('shows the change in progress instead of offering another', async () => {
    api.getEntityChanges.mockResolvedValue([entityChange()]);
    api.getChangeProcesses.mockResolvedValue([{ key: 'risk_review', name: 'Risk review', fields: ['risk_level'] }]);
    api.getEntityChange.mockResolvedValue(entityChange());
    const container = render(<EntityChanges projectId="p" entity={{ ...entity, openChangeRequestId: 'c1' }} />);
    await settle();
    expect(button(container, 'Propose a change')).toBeUndefined();
    expect(container.textContent).toContain('alice is changing this entity');
    click(button(container, 'New sanctions list')!);
    await settle();
    expect(container.textContent).toContain('1 of 2 approvals');
  });

  it('explains what to do when no process can change the entity', async () => {
    api.getEntityChanges.mockResolvedValue([]);
    api.getChangeProcesses.mockResolvedValue([]);
    const container = render(<EntityChanges projectId="p" entity={entity} />);
    await settle();
    expect(container.textContent).toContain('No deployed process can change this entity');
    expect(button(container, 'Propose a change')).toBeUndefined();
  });
});
