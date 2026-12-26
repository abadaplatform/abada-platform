import React, { act } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { render } from '@/test/render';
import type { StreamOptions } from '@/api/eventStream';
import { EngineAPI, type EngineUserTaskDTO } from '@/api/engine';
import { FALLBACK_POLL_MS, MIN_INTERVAL_MS, useWaitingWork } from './useWaitingWork';

const stream = vi.hoisted(() => ({ options: undefined as StreamOptions | undefined, close: vi.fn() }));
vi.mock('@/api/eventStream', () => ({
  openProjectStream: (_project: string, options: StreamOptions) => {
    stream.options = options;
    return { close: stream.close };
  },
}));

const task = (id: string, minute: number) =>
  ({ id, name: id, startDate: `2026-12-26T10:${String(minute).padStart(2, '0')}:00Z` }) as EngineUserTaskDTO;

let inbox: EngineUserTaskDTO[] = [];
let running = 0;
const onNewTask = vi.fn();

const Probe: React.FC<{ projectId?: string }> = ({ projectId = 'proj' }) => {
  const work = useWaitingWork(projectId, onNewTask);
  return <span>{work.tasks}/{work.runningInstances}</span>;
};

const settle = (ms = 0) => act(async () => { await vi.advanceTimersByTimeAsync(ms); });
const changed = async () => {
  act(() => stream.options!.onEvent({ seq: 1, eventType: 'TASK_CREATED' }));
  await settle(MIN_INTERVAL_MS + 500);
};
const setVisibility = async (state: DocumentVisibilityState) => {
  vi.spyOn(document, 'visibilityState', 'get').mockReturnValue(state);
  act(() => { document.dispatchEvent(new Event('visibilitychange')); });
  await settle();
};

beforeEach(() => {
  vi.useFakeTimers();
  inbox = [];
  running = 0;
  onNewTask.mockClear();
  stream.close.mockClear();
  // As the engine does: oldest first, with the total of all pages.
  vi.spyOn(EngineAPI, 'getTaskPage').mockImplementation(async (_project, _status, size = 100, page = 0) =>
    ({ items: inbox.slice(page * size, (page + 1) * size), total: inbox.length }));
  vi.spyOn(EngineAPI, 'getInstances').mockImplementation(async () =>
    ({ items: [], page: 0, pageSize: 1, total: running, totalPages: running }));
});
afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
  document.body.innerHTML = '';
});

describe('useWaitingWork', () => {
  it('counts what already waits without announcing it', async () => {
    inbox = [task('a', 1), task('b', 2)];
    running = 3;
    const container = render(<Probe />);
    await settle();
    expect(container.textContent).toBe('2/3');
    expect(EngineAPI.getInstances).toHaveBeenCalledWith('proj', { status: 'RUNNING', size: 1 });
    expect(onNewTask).not.toHaveBeenCalled();
  });

  it('announces a task that arrives, once, and not one that leaves', async () => {
    inbox = [task('a', 1)];
    const container = render(<Probe />);
    await settle();
    inbox = [task('a', 1), task('b', 2)];
    await changed();
    expect(container.textContent).toBe('2/0');
    expect(onNewTask).toHaveBeenCalledTimes(1);
    expect(onNewTask).toHaveBeenCalledWith(expect.objectContaining({ id: 'b' }), 2);

    inbox = [task('a', 1)];
    await changed();
    expect(container.textContent).toBe('1/0');
    expect(onNewTask).toHaveBeenCalledTimes(1);
  });

  it('keeps the last count when a read fails', async () => {
    inbox = [task('a', 1)];
    const container = render(<Probe />);
    await settle();
    vi.mocked(EngineAPI.getTaskPage).mockRejectedValue(new Error('down'));
    running = 1;
    await changed();
    expect(container.textContent).toBe('1/1');
  });

  it('closes the stream in a background tab, keeps counting, and announces on return', async () => {
    const container = render(<Probe />);
    await settle();
    await setVisibility('hidden');
    expect(stream.close).toHaveBeenCalled();
    inbox = [task('a', 1)];
    await settle(FALLBACK_POLL_MS);
    expect(container.textContent).toBe('1/0');
    expect(onNewTask).not.toHaveBeenCalled();
    await setVisibility('visible');
    expect(onNewTask).toHaveBeenCalledTimes(1);
  });

  it('asks nothing without a project', async () => {
    const container = render(<Probe projectId="" />);
    await settle(FALLBACK_POLL_MS);
    expect(container.textContent).toBe('0/0');
    expect(EngineAPI.getTaskPage).not.toHaveBeenCalled();
  });
});
