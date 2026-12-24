import React, { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { GitLink } from '@/api/gitLink';
import type { Project, ProjectDocument } from '@/api/projects';

const apl = (title: string) => `version: abada.io/v1
metadata:
  key: loan
  name: ${title}
flow:
  entry: start
  nodes:
    - id: start
      type: webhook
      next: end
    - id: end
      type: end
`;
let title = 'First';
let revision = 1;
let link: GitLink = { linked: false };
const saveDocument = vi.fn(async () => ({ id: 'd1', revision: ++revision, processKey: 'loan', updatedAt: '' }));
const documents = vi.fn(async (): Promise<ProjectDocument[]> => [{ id: 'd1', projectId: 'p1', processKey: 'loan', name: title,
  description: '', aplSource: apl(title), status: 'ACTIVE', revision, updatedAt: '2026-12-22T00:00:00Z' }]);
vi.mock('@/api/gitLink', () => ({ GitLinkAPI: { get: async () => link } }));
vi.mock('@/api/projects', async (original) => {
  const actual = await original<typeof import('@/api/projects')>();
  return { ...actual, ProjectAPI: { workflow: actual.ProjectAPI.workflow, documents, saveDocument, tree: async () => [], list: async () => [] } };
});
const { useProjectWorkspace } = await import('./useProjectWorkspace');

let workspace: ReturnType<typeof useProjectWorkspace>;
const Probe: React.FC = () => { workspace = useProjectWorkspace(true); return null; };
const project = { id: 'p1', name: 'Loans' } as Project;
const wait = (ms: number) => act(async () => { await vi.advanceTimersByTimeAsync(ms); });
let root: ReturnType<typeof createRoot>;

const open = async () => {
  root = createRoot(document.createElement('div'));
  await act(async () => { root.render(<Probe />); });
  await act(async () => { await workspace.openProject(project); });
  await wait(1);
};

beforeEach(() => { vi.useFakeTimers(); title = 'First'; revision = 1; documents.mockClear(); saveDocument.mockClear(); });
afterEach(() => { act(() => root.unmount()); vi.useRealTimers(); });

describe('a Git-managed project in the workspace', () => {
  it('drops edits and saves nothing, while another project still autosaves', async () => {
    link = { linked: true, status: 'SYNCED', commit: 'aaa' };
    await open();
    expect(workspace.gitManaged).toBe(true);
    act(() => workspace.updateActiveWorkflow((wf) => ({ ...wf, description: 'edited' })));
    await wait(2000);
    expect(workspace.currentWorkflow.description).toBe('');
    expect(saveDocument).not.toHaveBeenCalled();
    act(() => root.unmount());

    link = { linked: false };
    await open();
    act(() => workspace.updateActiveWorkflow((wf) => ({ ...wf, description: 'edited' })));
    await wait(2000);
    expect(saveDocument).toHaveBeenCalledTimes(1);
  });

  it('shows the files of a new commit and stays on the open process', async () => {
    link = { linked: true, status: 'SYNCED', commit: 'aaa' };
    await open();
    expect(documents).toHaveBeenCalledTimes(1);
    await wait(10_000);
    expect(documents).toHaveBeenCalledTimes(1);

    title = 'Second';
    link = { ...link, commit: 'bbb' };
    await wait(10_000);
    expect(documents).toHaveBeenCalledTimes(2);
    expect(workspace.currentWorkflow.name).toBe('Second');
    expect(workspace.activeWorkflowId).toBe('d1');
    await wait(2000);
    expect(saveDocument).not.toHaveBeenCalled();
  });
});

describe('a project synchronized both ways in the workspace', () => {
  const edit = (description: string) =>
    act(() => workspace.updateActiveWorkflow((wf) => ({ ...wf, description })));

  beforeEach(() => { link = { linked: true, mode: 'TWO_WAY', status: 'SYNCED', commit: 'aaa' }; });

  it('is edited and saved as usual, and its own commit changes nothing on screen', async () => {
    await open();
    expect(workspace.gitManaged).toBe(false);
    edit('edited');
    await wait(2000);
    expect(saveDocument).toHaveBeenCalledTimes(1);
    link = { ...link, commit: 'bbb' };
    await wait(10_000);
    expect(documents).toHaveBeenCalledTimes(2);
    expect(workspace.currentWorkflow.description).toBe('edited');
    expect(workspace.canUndo).toBe(true);
    expect(saveDocument).toHaveBeenCalledTimes(1);
  });

  it('does not commit the layout made when a process is opened, but saves it with the next edit', async () => {
    await open();
    act(() => workspace.updateActiveWorkflow((wf) => ({ ...wf, nodes: wf.nodes.map((node) => ({ ...node, x: 500 })) }), null));
    await wait(2000);
    expect(saveDocument).not.toHaveBeenCalled();
    edit('edited');
    await wait(2000);
    expect(saveDocument).toHaveBeenCalledWith('p1', expect.objectContaining({
      nodes: expect.arrayContaining([expect.objectContaining({ x: 500 })]) }));
  });

  it('shows what a push changed, and keeps an edit it overtook one Undo away', async () => {
    await open();
    await wait(9_500);
    title = 'Second';
    revision = 5;
    link = { ...link, commit: 'bbb' };
    saveDocument.mockRejectedValueOnce(new Error('409'));
    edit('mine');
    await wait(1_500);
    expect(workspace.currentWorkflow.name).toBe('Second');
    expect(workspace.currentWorkflow.description).toBe('');
    expect(workspace.currentWorkflow.revision).toBe(5);
    expect(workspace.overtakenEdits).toEqual(['Second']);
    act(() => workspace.undo());
    expect(workspace.currentWorkflow.description).toBe('mine');
    expect(workspace.currentWorkflow.revision).toBe(5);
  });
});
