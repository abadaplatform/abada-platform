import { act } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { buttons, click, render } from '@/test/render';
import type { GitLink } from '@/api/gitLink';

const sync = vi.fn(async (): Promise<GitLink> => ({ ...link, status: 'PENDING' }));
vi.mock('@/api/gitLink', () => ({ GitLinkAPI: { sync } }));
const { GitManagedBanner } = await import('./GitManagedBanner');

const link: GitLink = {
  linked: true, repository: 'https://git.example.com/team/loans.git', branch: 'main', status: 'SYNCED',
  commit: '1f0c2d3e4b5a69788796a5b4c3d2e1f001122334', commitMessage: 'Raise the limit', drift: [],
};
const show = (value: GitLink, onChange = vi.fn(), onOpenSettings = vi.fn()) =>
  render(<GitManagedBanner projectId="p1" link={value} onChange={onChange} onOpenSettings={onOpenSettings} />);

afterEach(() => { document.body.innerHTML = ''; sync.mockClear(); });

describe('GitManagedBanner', () => {
  it('names the repository, the branch and the commit, with a link to it', () => {
    const text = show(link).textContent;
    expect(text).toContain('git.example.com/team/loans on main at 1f0c2d3');
    expect(text).toContain('Read-only here');
    expect(document.querySelector('a')!.href).toBe(`https://git.example.com/team/loans/commit/${link.commit}`);
    expect(document.querySelector('[role="alert"], [role="status"]')).toBeNull();
  });

  it('shortens an SSH address and links nowhere it cannot know', () => {
    const container = show({ ...link, repository: 'git@git.example.com:team/loans.git' });
    expect(container.textContent).toContain('git.example.com/team/loans on main');
    expect(container.querySelector('a')).toBeNull();
  });

  it('shows the refused commit and its errors, and an unreachable server differently', () => {
    const refused = show({ ...link, status: 'FAILED',
      error: { message: 'processes/loan.apl.yaml: unknown node "nowhere"', commit: 'abcdef0123' } });
    expect(refused.querySelector('[role="alert"]')!.textContent).toContain('Commit abcdef0 was refused');
    expect(refused.textContent).toContain('unknown node "nowhere"');
    const offline = show({ ...link, status: 'FAILED', error: { message: 'Connection refused' } });
    expect(offline.querySelector('[role="alert"]')!.textContent).toContain('could not be read; Abada keeps trying');
  });

  it('shows a rolled back process as different from the branch', () => {
    const container = show({ ...link, drift: [{ processKey: 'loan', deployedVersion: 4, rollbackOf: 2, deployedBy: 'ops' }] });
    expect(container.querySelector('[role="status"]')!.textContent)
      .toContain('loan runs v4 (rolled back to v2 by ops), not the version in the branch');
  });

  it('asks for a synchronization and opens the settings', async () => {
    const onChange = vi.fn();
    const onOpenSettings = vi.fn();
    const container = show(link, onChange, onOpenSettings);
    const [syncNow, settings] = buttons(container);
    await act(async () => { click(syncNow); });
    expect(sync).toHaveBeenCalledWith('p1');
    expect(onChange).toHaveBeenCalledWith(expect.objectContaining({ status: 'PENDING' }));
    click(settings);
    expect(onOpenSettings).toHaveBeenCalled();
  });
});
