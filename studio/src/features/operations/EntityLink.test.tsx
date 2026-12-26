import React, { act } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { byLabel, buttons, click, render } from '@/test/render';
import { changeField, entityChange } from '@/test/entityChange';
import { EntityChangeCard } from './EntityChangeCard';
import { EntityLinksProvider } from './EntityLink';
import { EntityValue } from './EntityValue';
import { InstanceEntityPanel } from './InstanceEntityPanel';
import { linkListChange } from './entityFormat';

const api = vi.hoisted(() => ({ getEntityVersion: vi.fn(), getEntity: vi.fn() }));
vi.mock('@/api/engine', () => ({ EngineAPI: api }));

const settle = () => act(async () => { for (let i = 0; i < 4; i++) await Promise.resolve(); });
const link = (key: string, type: string, version = 1) => ({ id: key.toLowerCase(), type, key, version, chain_sha256: `chain-${key}-${version}` });

const stored: Record<string, Record<string, unknown>> = {
  'co-1': { name: 'Kivu Coffee', owners: [link('PER-1', 'person')] },
  'per-1': { full_name: 'Amina Kabila' },
};

const serve = () => {
  api.getEntityVersion.mockImplementation(async (_project: string, id: string, version: number) => ({
    entityId: id, version, chainSha256: `chain-${id.toUpperCase()}-${version}`, content: { data: stored[id] } }));
  api.getEntity.mockImplementation(async (_project: string, id: string) => ({ id, headVersion: id === 'co-1' ? 3 : 1 }));
};

afterEach(() => { vi.clearAllMocks(); document.body.innerHTML = ''; });

describe('entity links', () => {
  it('opens the linked version in place, and the links it holds in turn', async () => {
    serve();
    const onOpen = vi.fn();
    const container = render(
      <EntityLinksProvider projectId="p" onOpenEntity={onOpen}><EntityValue value={link('CO-1', 'company')} /></EntityLinksProvider>);
    expect(container.textContent).toContain('CO-1');
    expect(container.textContent).not.toContain('chain-');
    click(byLabel<HTMLButtonElement>(container, 'Show CO-1, version 1'));
    await settle();
    expect(api.getEntityVersion).toHaveBeenCalledWith('p', 'co-1', 1);
    expect(container.textContent).toContain('Kivu Coffee');
    expect(container.textContent).toContain('CO-1 is now at version 3. This link keeps version 1');

    click(byLabel<HTMLButtonElement>(container, 'Show PER-1, version 1'));
    await settle();
    expect(container.textContent).toContain('Amina Kabila');
    expect(container.textContent).not.toContain('PER-1 is now');
    click(buttons(container).find((button) => button.textContent?.includes('Open PER-1'))!);
    expect(onOpen).toHaveBeenCalledWith('per-1');
  });

  it('warns when the version read is not the one that was linked', async () => {
    serve();
    const container = render(
      <EntityLinksProvider projectId="p"><EntityValue value={{ ...link('PER-1', 'person'), chain_sha256: 'other' }} /></EntityLinksProvider>);
    click(byLabel<HTMLButtonElement>(container, 'Show PER-1, version 1'));
    await settle();
    expect(container.querySelector('[role="alert"]')?.textContent).toContain('not the one that was linked');
  });

  it('says who was added to a list and who was removed', () => {
    const before = [link('PER-1', 'person'), link('PER-2', 'person'), link('PER-3', 'person')];
    const after = [link('PER-2', 'person'), link('PER-3', 'person', 2), link('PER-4', 'person')];
    expect(linkListChange(before, after)).toMatchObject({ added: [{ key: 'PER-4' }], removed: [{ key: 'PER-1' }],
      moved: [{ from: { version: 1 }, to: { version: 2 } }], kept: [{ key: 'PER-2' }] });
    expect(linkListChange(null, after)?.added).toHaveLength(3);
    expect(linkListChange(['a'], ['b'])).toBeNull();
    expect(linkListChange([], [])).toBeNull();

    const container = render(<EntityChangeCard change={entityChange({ fields: [changeField({ name: 'owners', label: 'Owners', before, after })] })} />);
    const rows = [...container.querySelectorAll('tbody li')].map((row) => row.textContent?.replace(/\s+/g, ' ').trim());
    expect(rows).toEqual([
      'AddedPER-4 person · version 1', 'RemovedPER-1 person · version 1',
      'UpdatedPER-3 person · version 2was version 1', 'UnchangedPER-2 person · version 1'].map((row) => expect.stringContaining(row)));
  });

  it('lists the entities an instance created on the way', () => {
    const container = render(<InstanceEntityPanel projectId="p" entity={{ state: 'NONE', typeKey: null, typeVersion: null,
      businessKey: null, entity: null, fields: [], attached: [], created: [{ entityId: 'per-1', typeKey: 'person', businessKey: 'PER-1',
        version: 1, headVersion: 2, activityId: 'create_owner', attachedAt: '2026-12-26T10:00:00Z' }] }} />);
    const section = byLabel<HTMLElement>(container, 'Entities created on the way');
    expect(section.textContent).toContain('PER-1');
    expect(section.textContent).toContain('Created by step create_owner');
    expect(section.textContent).toContain('now at version 2');
    expect(container.textContent).not.toContain('does not create or read an entity');
  });
});
