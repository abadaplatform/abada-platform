import React, { act, useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { WorkflowFile } from '@/types';
import { buttons, byLabel, click, render, type } from '@/test/render';
import { DeployDialog } from './DeployDialog';

const api = vi.hoisted(() => ({ getEntities: vi.fn() }));
vi.mock('@/api/engine', () => ({ EngineAPI: api }));

const settle = () => act(async () => { await Promise.resolve(); await Promise.resolve(); });
const workflow = (entity?: Record<string, unknown>): WorkflowFile => ({ id: 'p', name: 'Review', category: '',
  fileType: 'apl', version: '1', updatedAt: '', nodes: [], edges: [], metadataExtras: entity ? { entity } : undefined });
const mount = async (file: WorkflowFile) => {
  const onConfirm = vi.fn().mockResolvedValue(undefined);
  let rerender = () => {};
  // Like the Studio, builds the default payload again on every render.
  const Host = () => {
    const [, setTick] = useState(0);
    rerender = () => act(() => setTick((tick) => tick + 1));
    return <DeployDialog workflow={file} projectId="proj" isOpen isDeploying={false} dryRunPassed
      defaultPayload={{}} onClose={vi.fn()} onConfirm={onConfirm} />;
  };
  const container = render(<Host />);
  await settle();
  const start = () => buttons(container).find((button) => button.textContent === 'Deploy & Start')!;
  return { container, onConfirm, start, rerender: () => rerender() };
};

afterEach(() => { vi.clearAllMocks(); document.body.innerHTML = ''; });

describe('starting a process on an entity', () => {
  it('asks for the entity and passes its business key', async () => {
    api.getEntities.mockResolvedValue([
      { id: 'e1', typeKey: 'customer_file', businessKey: 'CF-CD-000001', status: 'ACTIVE', headVersion: 3 },
      { id: 'e2', typeKey: 'customer_file', businessKey: 'CF-CD-000002', status: 'ERASED', headVersion: 1 },
    ]);
    const { container, onConfirm, start, rerender } = await mount(workflow({ type: 'customer_file', mode: 'read', result_variable: 'customer' }));
    expect(api.getEntities).toHaveBeenCalledWith('proj', { type: 'customer_file' });
    expect([...container.querySelectorAll('datalist option')].map((option) => option.getAttribute('value'))).toEqual(['CF-CD-000001']);
    click(start());
    await settle();
    expect(onConfirm).not.toHaveBeenCalled();
    expect(container.textContent).toContain('Choose the entity this process starts on.');
    type(byLabel(container, 'Entity to attach'), 'CF-CD-000001');
    expect(container.textContent).toContain('reads version 3');
    rerender();
    click(start());
    await settle();
    expect(onConfirm).toHaveBeenCalledWith({}, 'CF-CD-000001');
  });

  it('says that the instance proposes a change, and warns when one is already in progress', async () => {
    api.getEntities.mockResolvedValue([
      { id: 'e1', typeKey: 'customer_file', businessKey: 'CF-CD-000001', status: 'ACTIVE', headVersion: 3 },
      { id: 'e2', typeKey: 'customer_file', businessKey: 'CF-CD-000002', status: 'ACTIVE', headVersion: 1, openChangeRequestId: 'c1' },
    ]);
    const { container } = await mount(workflow({ type: 'customer_file', mode: 'change', result_variable: 'customer' }));
    type(byLabel(container, 'Entity to change'), 'CF-CD-000001');
    expect(container.textContent).toContain('proposes a change of version 3');
    type(byLabel(container, 'Entity to change'), 'CF-CD-000002');
    expect(container.textContent).toContain('Another change of this entity is in progress');
  });

  it('asks nothing for a process that creates an entity or has none', async () => {
    for (const file of [workflow(), workflow({ type: 'customer_file', mode: 'create' })]) {
      const { container, onConfirm, start } = await mount(file);
      expect(byLabel(container, 'Entity to attach')).toBeNull();
      click(start());
      await settle();
      expect(onConfirm).toHaveBeenCalledWith({}, undefined);
    }
    expect(api.getEntities).not.toHaveBeenCalled();
  });
});
