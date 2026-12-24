import { useCallback, useEffect, useRef, useState } from 'react';
import { GitLink, GitLinkAPI } from '@/api/gitLink';

const LINKED_POLL_MS = 10_000;
const BUSY_POLL_MS = 2_000;
const UNSENT_POLL_MS = 5_000;
const UNLINKED_POLL_MS = 60_000;

const pollDelay = (link: GitLink | null): number => {
  if (!link?.linked) return UNLINKED_POLL_MS;
  if (link.status === 'PENDING' || link.status === 'SYNCING') return BUSY_POLL_MS;
  return link.pending ? UNSENT_POLL_MS : LINKED_POLL_MS;
};

/**
 * The Git link of a project, kept current while the project is open: another person can link it, and a push can
 * change its files at any time. `null` until the first answer.
 */
export function useGitLink(projectId?: string) {
  const [state, setState] = useState<{ projectId?: string; link: GitLink | null }>({ link: null });
  const current = useRef(projectId);
  current.current = projectId;
  const link = state.projectId === projectId ? state.link : null;

  const setLink = useCallback((next: GitLink) => {
    setState({ projectId: current.current, link: next });
  }, []);

  const refresh = useCallback(async () => {
    if (!projectId) return;
    try {
      const next = await GitLinkAPI.get(projectId);
      if (current.current === projectId) setState({ projectId, link: next });
    } catch {
      // The last known state stays; the next poll tries again.
      if (current.current === projectId) setState((previous) => ({ ...previous }));
    }
  }, [projectId]);

  useEffect(() => { void refresh(); }, [refresh]);

  // `state` changes on every answer, so each answer schedules the next poll.
  useEffect(() => {
    if (!projectId) return;
    const timer = window.setTimeout(() => void refresh(), pollDelay(link));
    return () => window.clearTimeout(timer);
  }, [projectId, state, link, refresh]);

  return { gitLink: link, setGitLink: setLink, refreshGitLink: refresh };
}
