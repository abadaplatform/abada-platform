import { useCallback, useEffect, useRef, useState } from 'react';
import { EngineAPI, type EngineUserTaskDTO } from '@/api/engine';
import { useInstanceEvents } from '@/hooks/useInstanceEvents';

/** Live events refresh the counts at most this often: an agent step emits many. */
export const MIN_INTERVAL_MS = 2_000;
/** Polling while the event stream is live (a safety net), and while it is not. */
export const LIVE_POLL_MS = 60_000;
export const FALLBACK_POLL_MS = 15_000;

export interface WaitingWork {
  /** Open tasks in the caller's inbox for this project: claimable, or claimed by them. */
  tasks: number;
  /** Instances in progress in the project (suspended ones excluded, as in Operations). */
  runningInstances: number;
  /** Goes up each time the project may have changed; lists on screen reload on it. */
  tick: number;
}

const startedAt = (task: EngineUserTaskDTO): number => Date.parse(task.startDate ?? '') || 0;

/** The inbox total and its most recent task: two one-row reads, since the engine lists oldest first. */
async function loadInbox(projectId: string): Promise<{ total: number; newest?: EngineUserTaskDTO }> {
  const first = await EngineAPI.getTaskPage(projectId, undefined, 1);
  if (first.total <= 1) return { total: first.total, newest: first.items[0] };
  const last = await EngineAPI.getTaskPage(projectId, undefined, 1, first.total - 1);
  return { total: last.total, newest: last.items[0] };
}

const isVisible = () => document.visibilityState !== 'hidden';

function usePageVisible(): boolean {
  const [visible, setVisible] = useState(isVisible);
  useEffect(() => {
    const update = () => setVisible(isVisible());
    document.addEventListener('visibilitychange', update);
    return () => document.removeEventListener('visibilitychange', update);
  }, []);
  return visible;
}

/**
 * What waits in the project, for the navigation badges. `onNewTask` is called when a task
 * reaches the caller's inbox after the first load. In a background tab the event stream is
 * closed (browsers allow few connections per host) and polling keeps the counts; a task that
 * arrived meanwhile is announced when the tab is shown again.
 */
export function useWaitingWork(projectId: string | undefined,
  onNewTask: (task: EngineUserTaskDTO, waiting: number) => void): WaitingWork {
  const visible = usePageVisible();
  const [work, setWork] = useState<{ projectId?: string; tasks: number; runningInstances: number }>(
    { tasks: 0, runningInstances: 0 });
  const [tick, setTick] = useState(0);
  const announce = useRef(onNewTask);
  useEffect(() => { announce.current = onNewTask; }, [onNewTask]);
  /** The latest arrival the user knows about, per project; undefined until the first load. */
  const known = useRef<{ projectId: string; id?: string; at: number } | undefined>(undefined);
  const request = useRef(0);
  const lastLoad = useRef(0);

  const refresh = useCallback(async () => {
    if (!projectId) return;
    const mine = ++request.current;
    lastLoad.current = Date.now();
    // A failed read keeps the last count: a badge that vanishes would say nothing waits.
    const [inbox, running] = await Promise.all([
      loadInbox(projectId).catch(() => null),
      EngineAPI.getInstances(projectId, { status: 'RUNNING', size: 1 }).catch(() => null),
    ]);
    if (mine !== request.current) return;
    setWork((previous) => {
      const base = previous.projectId === projectId ? previous : { tasks: 0, runningInstances: 0 };
      return { projectId, tasks: inbox?.total ?? base.tasks, runningInstances: running?.total ?? base.runningInstances };
    });
    if (!inbox) return;
    const { newest, total } = inbox;
    if (known.current?.projectId !== projectId) {
      known.current = { projectId, id: newest?.id, at: newest ? startedAt(newest) : 0 };
    } else if (newest && isVisible() && newest.id !== known.current.id && startedAt(newest) >= known.current.at) {
      known.current = { projectId, id: newest.id, at: startedAt(newest) };
      announce.current(newest, total);
    }
  }, [projectId]);

  const pending = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const stream = useInstanceEvents(visible ? projectId : undefined, undefined, useCallback(() => {
    if (pending.current) return;
    pending.current = setTimeout(() => {
      pending.current = undefined;
      setTick((value) => value + 1);
      void refresh();
    }, Math.max(0, lastLoad.current + MIN_INTERVAL_MS - Date.now()));
  }, [refresh]));

  // On opening a project, and on coming back to the tab.
  useEffect(() => {
    if (!visible) return;
    setTick((value) => value + 1);
    void refresh();
  }, [visible, refresh]);

  useEffect(() => {
    const timer = window.setInterval(() => {
      setTick((value) => value + 1);
      void refresh();
    }, stream === 'live' ? LIVE_POLL_MS : FALLBACK_POLL_MS);
    return () => window.clearInterval(timer);
  }, [stream, refresh]);

  // A project the user has left neither refreshes nor answers late.
  useEffect(() => () => {
    request.current += 1;
    clearTimeout(pending.current);
    pending.current = undefined;
  }, [refresh]);

  const current = work.projectId === projectId;
  return { tasks: current ? work.tasks : 0, runningInstances: current ? work.runningInstances : 0, tick };
}
