import { act, useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { buttons, byLabel, click, render, type } from '@/test/render';
import type { GitLink, GitLinkRequest } from '@/api/gitLink';
import type { Project } from '@/api/projects';

const linked: GitLink = {
  linked: true, repository: 'https://git.example.com/team/loans.git', branch: 'main', authType: 'HTTPS_TOKEN',
  secretHint: '****1234', pollIntervalSeconds: 300, webhookPath: '/api/v1/git-webhooks/w1', status: 'PENDING',
};
const linkProject = vi.fn(async (_id: string, _request: GitLinkRequest): Promise<GitLink> => ({ ...linked, webhookSecret: 'only-once' }));
const unlink = vi.fn(async () => undefined);
vi.mock('@/api/gitLink', () => ({ GitLinkAPI: { link: linkProject, unlink } }));
const { GitLinkPanel } = await import('./GitLinkPanel');
const { ProjectDialog } = await import('@/components/ProjectDialog');

const button = (container: Element, text: string) => buttons(container).find((item) => item.textContent?.trim() === text)!;
const field = (container: Element, label: string) => [...container.querySelectorAll('label')]
  .find((item) => item.textContent?.startsWith(label))!.querySelector('input, select, textarea') as HTMLInputElement;

afterEach(() => { document.body.innerHTML = ''; linkProject.mockClear(); unlink.mockClear(); vi.restoreAllMocks(); });

describe('GitLinkPanel', () => {
  it('links with a token and never hands the webhook secret to the rest of Studio', async () => {
    const onChange = vi.fn();
    const container = render(<GitLinkPanel projectId="p1" link={{ linked: false }} canManage onChange={onChange} />);
    expect(button(container, 'Link project').disabled).toBe(true);
    type(field(container, 'Repository URL'), ' https://git.example.com/team/loans.git ');
    type(field(container, 'Access token'), 'glpat-secret');
    await act(async () => { container.querySelector('form')!.requestSubmit(); });
    expect(linkProject).toHaveBeenCalledWith('p1', {
      repository: 'https://git.example.com/team/loans.git', branch: 'main', mode: 'TWO_WAY', authType: 'HTTPS_TOKEN',
      secret: 'glpat-secret', pollIntervalSeconds: 300, replaceExisting: false,
    });
    expect(onChange.mock.calls[0][0].webhookSecret).toBeUndefined();
    expect(field(container, 'Access token').value).toBe('');
  });

  it('says that an empty repository gets its branch, only when Studio may write to it', () => {
    const container = render(<GitLinkPanel projectId="p1" link={{ linked: false }} canManage onChange={vi.fn()} />);
    expect(container.textContent).toContain('A new, empty repository is fine');
    click(container.querySelectorAll('input[name="git-sync-mode"]')[1]);
    expect(container.textContent).not.toContain('A new, empty repository is fine');
    expect(container.textContent).toContain('The branch must already exist');
  });

  it('shows the webhook address, and the secret once', async () => {
    const container = render(<GitLinkPanel projectId="p1" link={linked} canManage onChange={vi.fn()} />);
    expect(byLabel(container, 'Webhook URL').textContent).toBe(`${window.location.origin}/api/v1/git-webhooks/w1`);
    expect(byLabel(container, 'Webhook secret')).toBeNull();
    await act(async () => { container.querySelector('form')!.requestSubmit(); });
    expect(linkProject.mock.calls[0][1]).not.toHaveProperty('secret');
    expect(byLabel(container, 'Webhook secret').textContent).toBe('only-once');
  });

  it('still shows the secret in the project dialog once the project has become linked', async () => {
    const project = { id: 'p1', name: 'Loans', currentUserRoles: ['OWNER'] } as unknown as Project;
    const Dialog = () => {
      const [link, setLink] = useState<GitLink>({ linked: false });
      return <ProjectDialog isOpen projects={[project]} activeProject={project} gitLink={link} onGitLinkChange={setLink}
        initialTab="git" onClose={vi.fn()} onOpen={vi.fn()} onCreated={vi.fn()} />;
    };
    const container = render(<Dialog />);
    type(field(container, 'Repository URL'), 'https://git.example.com/team/loans.git');
    type(field(container, 'Access token'), 'glpat-secret');
    await act(async () => { container.querySelector('form')!.requestSubmit(); });
    expect(button(container, 'Unlink from Git')).toBeDefined();
    expect(byLabel(container, 'Webhook secret').textContent).toBe('only-once');
  });

  it('asks for a deploy key when the address is an SSH one, and for the credential of a new repository', () => {
    const container = render(<GitLinkPanel projectId="p1" link={linked} canManage onChange={vi.fn()} />);
    expect(button(container, 'Save').disabled).toBe(false);
    type(field(container, 'Repository URL'), 'git@git.example.com:team/loans.git');
    expect(field(container, 'Private deploy key').tagName).toBe('TEXTAREA');
    expect(button(container, 'Save').disabled).toBe(true);
    expect(container.textContent).toContain('Replace what Studio holds');
  });

  it('needs a credential to change the branch from Studio, and none to read a public one', async () => {
    const container = render(<GitLinkPanel projectId="p1" link={{ linked: false }} canManage onChange={vi.fn()} />);
    type(field(container, 'Repository URL'), 'https://git.example.com/team/loans.git');
    expect(field(container, 'Access').disabled).toBe(true);
    expect(container.textContent).toContain('needs read and write access');
    expect(container.textContent).toContain('you choose the version to keep of each file that differs');
    act(() => container.querySelectorAll<HTMLInputElement>('input[type="radio"]')[1].click());
    type(field(container, 'Access'), 'NONE');
    await act(async () => { container.querySelector('form')!.requestSubmit(); });
    expect(linkProject.mock.calls[0][1]).toMatchObject({ mode: 'READ_ONLY', authType: 'NONE' });
  });

  it('keeps the direction of a linked project, and warns that unlinking leaves changes unsent', async () => {
    const pending = { since: '', commitAt: '', editors: ['alice'] };
    const container = render(<GitLinkPanel projectId="p1" link={{ ...linked, mode: 'TWO_WAY', pending }} canManage onChange={vi.fn()} />);
    expect(container.querySelector<HTMLInputElement>('input[type="radio"]')!.checked).toBe(true);
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false);
    await act(async () => { click(button(container, 'Unlink from Git')); });
    expect(confirm.mock.calls[0][0]).toContain('including those not sent yet');
    const readOnly = render(<GitLinkPanel projectId="p1" link={linked} canManage onChange={vi.fn()} />);
    expect(readOnly.querySelectorAll<HTMLInputElement>('input[type="radio"]')[1].checked).toBe(true);
  });

  it('unlinks after confirmation, and only an owner sees the form', async () => {
    const onChange = vi.fn();
    const container = render(<GitLinkPanel projectId="p1" link={linked} canManage onChange={onChange} />);
    const confirm = vi.spyOn(window, 'confirm').mockReturnValueOnce(false).mockReturnValueOnce(true);
    await act(async () => { click(button(container, 'Unlink from Git')); });
    expect(unlink).not.toHaveBeenCalled();
    await act(async () => { click(button(container, 'Unlink from Git')); });
    expect(confirm).toHaveBeenCalledTimes(2);
    expect(onChange).toHaveBeenCalledWith({ linked: false });

    const viewer = render(<GitLinkPanel projectId="p1" link={linked} canManage={false} onChange={vi.fn()} />);
    expect(viewer.querySelector('form')).toBeNull();
    expect(viewer.textContent).toContain('Only project owners can change the link');
  });
});
