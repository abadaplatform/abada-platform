import { act } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { buttons, click, render } from '@/test/render';
import type { GitLink } from '@/api/gitLink';

const sync = vi.fn(async (): Promise<GitLink> => ({ ...link, status: 'PENDING' }));
const resolve = vi.fn(async (): Promise<GitLink> => ({ ...link, mode: 'TWO_WAY', status: 'SYNCING' }));
vi.mock('@/api/gitLink', () => ({ GitLinkAPI: { sync, resolve } }));
const { GitManagedBanner } = await import('./GitManagedBanner');

const link: GitLink = {
  linked: true, repository: 'https://git.example.com/team/loans.git', branch: 'main', status: 'SYNCED',
  commit: '1f0c2d3e4b5a69788796a5b4c3d2e1f001122334', commitMessage: 'Raise the limit', drift: [],
};
const show = (value: GitLink, onChange = vi.fn(), onOpenSettings = vi.fn()) =>
  render(<GitManagedBanner projectId="p1" link={value} onChange={onChange} onOpenSettings={onOpenSettings} />);

afterEach(() => { document.body.innerHTML = ''; sync.mockClear(); resolve.mockClear(); localStorage.clear(); });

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

describe('GitManagedBanner of a two-way project', () => {
  const twoWay: GitLink = { ...link, mode: 'TWO_WAY' };

  it('always says that changes are committed, and explains it until it is understood', () => {
    const container = show(twoWay);
    expect(container.textContent).toContain('Your changes here are committed to main automatically');
    expect(container.textContent).not.toContain('Read-only');
    expect(container.querySelector('[role="note"]')!.textContent).toContain('goes live only when you deploy it');
    click(buttons(container).find((item) => item.textContent === 'Understood')!);
    expect(container.querySelector('[role="note"]')).toBeNull();
    const again = show(twoWay);
    expect(again.querySelector('[role="note"]')).toBeNull();
    expect(again.textContent).toContain('committed to main automatically');
  });

  it('shows whose changes wait for a commit, and sends them at once', async () => {
    const pending = { since: '2026-12-24T08:00:00Z', commitAt: '2026-12-24T08:00:30Z', editors: ['alice', 'bob'] };
    const container = show({ ...twoWay, pending });
    expect(container.querySelector('[role="status"]')!.textContent).toContain('Changes by alice and bob are not in Git yet');
    await act(async () => { click(buttons(container).find((item) => item.textContent === 'Commit now')!); });
    expect(sync).toHaveBeenCalledWith('p1');
  });

  it('tells a refused push from a refused commit', () => {
    const container = show({ ...twoWay, status: 'FAILED', error: { kind: 'PUSH', message: 'protected branch', commit: 'abcdef0123' } });
    expect(container.querySelector('[role="alert"]')!.textContent).toContain('Git did not accept the changes made in Studio');
    expect(container.textContent).toContain('protected branch');
  });

  it('asks for the version of every file in conflict before it synchronizes again', async () => {
    const onChange = vi.fn();
    const files = ['processes/loan.apl.yaml', 'resources/rates.csv'];
    const container = show({ ...twoWay, status: 'CONFLICT', conflicts: files, error: { kind: 'CONFLICT', message: 'changed twice' } }, onChange);
    expect(container.textContent).not.toContain('changed twice');
    const keep = buttons(container).find((item) => item.textContent === 'Keep these versions')!;
    const radios = [...container.querySelectorAll<HTMLInputElement>('input[type="radio"]')];
    expect(radios).toHaveLength(4);
    act(() => radios[0].click());
    expect(keep.disabled).toBe(true);
    act(() => radios[3].click());
    await act(async () => { container.querySelector('form')!.requestSubmit(); });
    expect(resolve).toHaveBeenCalledWith('p1', { [files[0]]: 'STUDIO', [files[1]]: 'GIT' });
    expect(onChange).toHaveBeenCalledWith(expect.objectContaining({ status: 'SYNCING' }));
  });
});
