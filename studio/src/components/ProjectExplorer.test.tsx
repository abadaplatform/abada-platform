import React, { act } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { buttons, byLabel, click, render, type } from '@/test/render';
import type { ProjectTreeNode } from '@/api/projects';

const tree: ProjectTreeNode[] = [{
  id: 'forms-root', kind: 'FOLDER', name: 'forms', fileName: null, processKey: null,
  contentType: null, status: null, path: 'forms', revision: 0, system: true, children: [],
}, {
  id: 'resources-root', kind: 'FOLDER', name: 'resources', fileName: null, processKey: null,
  contentType: null, status: null, path: 'resources', revision: 0, system: true, children: [{
    id: 'notes', kind: 'RESOURCE', name: 'notes.md', fileName: null, processKey: null,
    contentType: 'text/markdown', status: 'RESOURCE', path: 'resources/notes.md', revision: 3, children: [],
  }],
}, {
  id: 'tests-root', kind: 'FOLDER', name: 'tests', fileName: null, processKey: null,
  contentType: null, status: null, path: 'tests', revision: 0, system: true, children: [],
}];

const createResource = vi.fn(async (..._args: unknown[]) => ({ id: 'r1' }));
const replaceResource = vi.fn(async () => ({ id: 'notes' }));

vi.mock('@/api/projects', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/projects')>();
  return {
    ...actual,
    ProjectAPI: {
      tree: vi.fn(async () => tree),
      createResource,
      replaceResource,
      getResource: vi.fn(async () => ({
        id: 'notes', name: 'notes.md', kind: 'RESOURCE', contentType: 'text/markdown', revision: 3,
        sizeBytes: 5, sha256: 'abcdefabcdef00', contentBase64: btoa('Hello'),
      })),
      documents: vi.fn(async () => []),
    },
  };
});

vi.mock('@/api/apl', () => ({ AplAPI: { validate: vi.fn(async () => ({ valid: true, issues: [] })) } }));

const { ProjectExplorer } = await import('./ProjectExplorer');

const settle = () => act(async () => { await Promise.resolve(); await Promise.resolve(); });

afterEach(() => { document.body.innerHTML = ''; createResource.mockClear(); });

const button = (text: string) => buttons(document.body).find((candidate) => candidate.textContent?.trim() === text)!;
const typeArea = (area: HTMLTextAreaElement, value: string) => act(() => {
  Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')!.set!.call(area, value);
  area.dispatchEvent(new Event('input', { bubbles: true }));
});

const renderExplorer = async (readOnly = false) => {
  const container = render(<ProjectExplorer projectId="p1" activeWorkflowId={undefined} workflows={[]}
    onSelectWorkflow={() => undefined} onActivateWorkflow={() => undefined}
    onRemoveDocument={() => undefined} onNewWorkflow={() => undefined} readOnly={readOnly} />);
  await settle();
  return container;
};

describe('project explorer forms folder', () => {
  it('creates a form from a blank designer, without importing a file', async () => {
    const container = await renderExplorer();
    click(byLabel(container, 'New form'));
    expect(document.body.textContent).toContain('new form in forms/');
    expect(document.body.textContent).not.toContain('Import File');

    const save = buttons(document.body).find((button) => button.textContent?.includes('Save form'))!;
    click(save);
    await settle();

    expect(createResource).toHaveBeenCalledWith('p1', 'new-form.json', 'FORM', 'application/json',
      expect.any(String), 'forms-root');
    expect(document.body.textContent).not.toContain('new form in forms/');
  });

  it('keeps importing a form JSON file as a separate action', async () => {
    const container = await renderExplorer();
    click(byLabel(container, 'Import form JSON'));
    expect(document.body.textContent).toContain('Import File into forms/');
  });
});

describe('project explorer resources folder', () => {
  it('creates an entity type from the designer, named after its key', async () => {
    const container = await renderExplorer();
    click(byLabel(container, 'New resource in resources'));
    click(byLabel(document.body, 'New Entity type'));
    expect(document.body.textContent).toContain('new entity type in resources/');

    click(buttons(document.body).find((button) => button.textContent?.includes('Save type'))!);
    await settle();

    expect(createResource).toHaveBeenCalledWith('p1', 'new_entity.entity.yaml', 'ENTITY_TYPE', 'application/yaml',
      expect.any(String), 'resources-root');
    expect(document.body.textContent).not.toContain('new entity type in resources/');
  });

  it('designs a tool server without a file, and says what is missing first', async () => {
    const container = await renderExplorer();
    click(byLabel(container, 'New resource in resources'));
    expect(document.body.textContent).not.toContain('Import File');
    click(byLabel(document.body, 'New Tool server (MCP)'));
    click(button('Save server'));
    expect(document.body.textContent).toContain('Not saved: Give the server a name');
    expect(createResource).not.toHaveBeenCalled();

    type(document.body.querySelector('#tool-server-name')!, 'payments');
    type(document.body.querySelector('#tool-server-url')!, 'https://payments.example.com/mcp');
    click(button('Add a tool'));
    createResource.mockRejectedValueOnce(new Error('400 tool server already exists'));
    click(button('Save server'));
    await settle();
    expect(document.body.textContent).toContain('Not saved: 400 tool server already exists');

    click(button('Save server'));
    await settle();
    expect(createResource).toHaveBeenLastCalledWith('p1', 'payments.yaml', 'TOOL_SERVER', 'application/yaml',
      expect.any(String), 'resources-root');
    expect(atob(createResource.mock.lastCall![4] as string)).toContain('new_tool:\n    policy: read');
    expect(byLabel(document.body, 'Tool server designer')).toBeNull();
  });

  it('writes a text file, typed by its name; a folder with one choice opens it at once', async () => {
    const container = await renderExplorer();
    click(byLabel(container, 'New resource in tests'));
    type(byLabel(document.body, 'File name'), 'claim.json');
    typeArea(byLabel(document.body, 'File content'), '{"a": 1}');
    click(button('Save file'));
    await settle();
    expect(createResource).toHaveBeenCalledWith('p1', 'claim.json', 'RESOURCE', 'application/json', btoa('{"a": 1}'), 'tests-root');
  });

  it('edits an existing text file in place', async () => {
    await renderExplorer();
    click([...document.body.querySelectorAll('span')].find((span) => span.textContent === 'notes.md')!);
    await settle();
    click(button('Edit'));
    typeArea(byLabel(document.body, 'File content'), 'Hello again');
    click(button('Save file'));
    await settle();
    expect(replaceResource).toHaveBeenCalledWith('p1', 'notes', 'text/markdown', btoa('Hello again'), 3);
  });

  it('keeps importing a file as a separate action', async () => {
    const container = await renderExplorer();
    click(byLabel(container, 'Import file into resources'));
    expect(document.body.textContent).toContain('Import File into resources/');
    click(button('Cancel'));
    click(byLabel(container, 'New resource in resources'));
    click(button('Import an existing file instead'));
    expect(document.body.textContent).toContain('Import File into resources/');
  });

  it('offers neither in a Git-managed project', async () => {
    const container = await renderExplorer(true);
    expect(byLabel(container, 'New resource in resources')).toBeNull();
    expect(byLabel(container, 'Import file into resources')).toBeNull();
    click([...document.body.querySelectorAll('span')].find((span) => span.textContent === 'notes.md')!);
    await settle();
    expect(button('Edit')).toBeUndefined();
  });
});
