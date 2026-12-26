import React, { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, it, vi } from 'vitest';
import '@/test/render';
import { click, type } from '@/test/render';
import { EngineAPI, type EngineUserTaskDTO } from '@/api/engine';
import { MotionProvider } from '@/components/ui';
import { ToastProvider } from '@/components/ToastContext';
import { TaskInbox } from './TaskInbox';

const task = (id: string) => ({ id, name: `Task ${id}`, status: 'CLAIMED', projectId: 'proj', formKey: 'note',
  startDate: '2026-12-26T10:00:00Z', variables: {} }) as unknown as EngineUserTaskDTO;

describe('TaskInbox live reload', () => {
  let root: Root;
  afterEach(() => {
    act(() => root.unmount());
    vi.restoreAllMocks();
    document.body.innerHTML = '';
  });

  it('adds an arriving task without closing or clearing the one being filled', async () => {
    const list = vi.spyOn(EngineAPI, 'getTasks').mockResolvedValue([task('a')]);
    vi.spyOn(EngineAPI, 'getTaskForm').mockResolvedValue({ formKey: 'note', pinned: true, revision: 1,
      schema: { fields: [{ id: 'note', type: 'text', label: 'Note' }] } } as never);
    const container = document.body.appendChild(document.createElement('div'));
    root = createRoot(container);
    const show = (liveTick: number) => act(async () => {
      root.render(<MotionProvider><ToastProvider><TaskInbox projectId="proj" liveTick={liveTick} /></ToastProvider></MotionProvider>);
    });
    await show(1);
    await act(async () => { click([...container.querySelectorAll('button')].find((b) => b.textContent?.includes('Task a'))!); });
    type(container.querySelector<HTMLInputElement>('input')!, 'half typed');

    // The open task is not in the answer any more: someone else may have taken it.
    list.mockResolvedValue([task('b')]);
    await show(2);
    expect(container.textContent).toContain('Task b');
    expect(container.querySelector<HTMLInputElement>('input')!.value).toBe('half typed');
  });
});
