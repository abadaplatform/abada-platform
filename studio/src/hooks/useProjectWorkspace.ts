import { useState, useRef, useEffect, useCallback } from 'react';
import { Project, ProjectAPI } from '@/api/projects';
import { useGitLink } from '@/hooks/useGitLink';
import { WorkflowFile, LANGUAGE_VERSION_ABADA_IO_V1 } from '@/types';
import { workflowFingerprint } from '@/lib/run/workflowFingerprint';
import { config } from '@/config/runtime';
import { ensureLeadTriageStarter } from '@/lib/starter/leadTriage';
import {
  WorkflowHistory, emptyHistory, record as recordEdit, redo as redoEdit, undo as undoEdit, withContent,
} from '@/lib/history/workflowHistory';

export const createEmptyWorkflow = (
  id: string,
  name = 'Untitled Process',
  processKey = 'untitled_process',
  category: WorkflowFile['category'] = 'custom',
): WorkflowFile => ({
  id,
  name,
  processKey: /^[a-z]/.test(processKey) ? processKey : `process_${processKey}`,
  category,
  fileType: 'apl',
  languageVersion: LANGUAGE_VERSION_ABADA_IO_V1,
  version: '1.0.0',
  updatedAt: 'Just now',
  nodes: [],
  edges: [],
});

export function useProjectWorkspace(authenticated: boolean) {
  const bootstrapWorkflow = useRef(createEmptyWorkflow('bootstrap-draft'));
  const [workflows, setWorkflows] = useState<WorkflowFile[]>([]);
  const [activeWorkflowId, setActiveWorkflowId] = useState<string>('');
  const [projects, setProjects] = useState<Project[]>([]);
  const [activeProject, setActiveProject] = useState<Project | undefined>();
  const [showProjects, setShowProjects] = useState(false);
  const [treeRefreshKey, setTreeRefreshKey] = useState(0);
  const [workspaceStatus, setWorkspaceStatus] = useState<'loading' | 'seeding' | 'ready' | 'error'>('loading');
  const [workspaceError, setWorkspaceError] = useState<string | null>(null);

  const persistedFingerprint = useRef(new Map<string, string>());
  const failedAutosaveFingerprint = useRef(new Map<string, string>());
  const persistedProcessKeys = useRef(new Map<string, string>());
  const creatingWorkflowIds = useRef(new Set<string>());
  const processesRootId = useRef<string | undefined>(undefined);
  const materializedDraftId = useRef<string | undefined>(undefined);
  // Undo/redo per process document, keyed by workflow id (re-keyed when a
  // draft is first saved and receives its document id).
  const histories = useRef(new Map<string, WorkflowHistory>());
  const [historyVersion, setHistoryVersion] = useState(0);

  // A read-only Git project (G3) is changed by commits only: nothing here edits or saves its files.
  // A two-way one (G4) is edited as usual, and the engine commits what is saved.
  const { gitLink, setGitLink, refreshGitLink } = useGitLink(authenticated ? activeProject?.id : undefined);
  const gitTwoWay = gitLink?.linked === true && gitLink.mode === 'TWO_WAY';
  const gitManaged = gitLink?.linked === true && !gitTwoWay;
  /** Processes whose last local edit was overtaken by a commit; that edit is one Undo away. */
  const [overtakenEdits, setOvertakenEdits] = useState<string[]>([]);
  const saves = useRef({ running: 0, finished: 0 });
  const shownWorkflows = useRef(workflows);
  shownWorkflows.current = workflows;
  const shownCommit = useRef<{ projectId: string; commit?: string } | null>(null);

  const currentWorkflow = workflows.find((w) => w.id === activeWorkflowId)
    || workflows[0] || bootstrapWorkflow.current;

  /** Shows the loaded documents as the saved ones. */
  const showDocuments = useCallback((loaded: WorkflowFile[]) => {
    loaded.forEach((workflow) => {
      persistedFingerprint.current.set(workflow.id, workflowFingerprint(workflow));
      if (workflow.documentId && workflow.processKey) {
        persistedProcessKeys.current.set(workflow.documentId, workflow.processKey);
      }
    });
    setWorkflows(loaded);
  }, []);

  /**
   * Shows the files of a new commit in a project that is also edited here: only what the commit changed is replaced,
   * and an edit it overtakes stays available as an undo step.
   */
  const mergeDocuments = useCallback((loaded: WorkflowFile[]) => {
    const local = shownWorkflows.current;
    const overtaken: string[] = [];
    const merged = loaded.map((workflow) => {
      const shown = local.find((item) => item.id === workflow.id);
      if (shown && shown.revision === workflow.revision) return shown;
      const before = shown && workflowFingerprint(shown);
      const edited = !!before && before !== persistedFingerprint.current.get(workflow.id);
      persistedFingerprint.current.set(workflow.id, workflowFingerprint(workflow));
      failedAutosaveFingerprint.current.delete(workflow.id);
      if (workflow.documentId && workflow.processKey) {
        persistedProcessKeys.current.set(workflow.documentId, workflow.processKey);
      }
      if (shown && before !== workflowFingerprint(workflow)) {
        histories.current.delete(workflow.id);
        if (edited) {
          histories.current.set(workflow.id, recordEdit(emptyHistory(), shown, workflow, 'git-commit', Date.now()));
          overtaken.push(workflow.name);
        }
      }
      return workflow;
    });
    const drafts = local.filter((item) => !item.documentId);
    const next = [...drafts, ...merged];
    setWorkflows(next);
    setHistoryVersion((value) => value + 1);
    setActiveWorkflowId((id) => (next.some((workflow) => workflow.id === id) ? id : next[0]?.id ?? ''));
    if (overtaken.length) setOvertakenEdits(overtaken);
  }, []);

  const openProject = useCallback(async (project: Project) => {
    setActiveProject(project);
    localStorage.setItem('abada.studio.projectId', project.id);
    const [documents, tree] = await Promise.all([
      ProjectAPI.documents(project.id),
      ProjectAPI.tree(project.id),
    ]);
    processesRootId.current = tree
      .find((node) => node.kind === 'FOLDER' && node.name === 'processes')?.id;
    if (documents.length) {
      const loaded = documents.map(ProjectAPI.workflow);
      showDocuments(loaded);
      setActiveWorkflowId(loaded[0].id);
    } else {
      setWorkflows([]);
      setActiveWorkflowId('');
    }
    setTreeRefreshKey((val) => val + 1);
  }, [showDocuments]);

  // A synchronized commit changed the project's files: show them, and stay on the open process if it is still there.
  const activeProjectId = activeProject?.id;
  const linkedCommit = gitLink?.commit;
  useEffect(() => {
    if (!activeProjectId || !gitLink) return;
    const shown = shownCommit.current;
    shownCommit.current = { projectId: activeProjectId, commit: linkedCommit };
    if (shown?.projectId !== activeProjectId || !linkedCommit || shown.commit === linkedCommit) return;
    const stillShown = () => shownCommit.current?.projectId === activeProjectId && shownCommit.current.commit === linkedCommit;
    const load = async (): Promise<void> => {
      const finished = saves.current.finished;
      const loaded = (await ProjectAPI.documents(activeProjectId)).map(ProjectAPI.workflow);
      if (!stillShown()) return;
      // A save that ran meanwhile makes this answer older or newer than what is on screen.
      if (saves.current.running > 0 || saves.current.finished !== finished) {
        await new Promise((resolve) => window.setTimeout(resolve, 300));
        return stillShown() ? load() : undefined;
      }
      if (gitTwoWay) mergeDocuments(loaded);
      else {
        histories.current.clear();
        showDocuments(loaded);
        setActiveWorkflowId((id) => (loaded.some((workflow) => workflow.id === id) ? id : loaded[0]?.id ?? ''));
      }
      setTreeRefreshKey((val) => val + 1);
    };
    load().catch((reason) => console.error('The synchronized files could not be loaded', reason));
  }, [activeProjectId, gitLink, gitTwoWay, linkedCommit, showDocuments, mergeDocuments]);

  // What is saved or changed in the project tree shows at once as waiting for its commit.
  useEffect(() => {
    if (gitTwoWay && treeRefreshKey > 0) void refreshGitLink();
  }, [gitTwoWay, treeRefreshKey, refreshGitLink]);

  const initializeWorkspace = useCallback(async () => {
    if (!authenticated) return;
    setWorkspaceStatus('loading');
    setWorkspaceError(null);
    try {
      let available = await ProjectAPI.list();
      let seededProject: Project | undefined;
      if (config.starterWorkflowEnabled) {
        setWorkspaceStatus('seeding');
        const result = await ensureLeadTriageStarter(available);
        available = result.projects;
        seededProject = result.project;
      }
      setProjects(available);
      const remembered = localStorage.getItem('abada.studio.projectId');
      const selected = seededProject
        || available.find((project) => project.id === remembered)
        || available[0];
      if (selected) await openProject(selected);
      else setShowProjects(true);
      setWorkspaceStatus('ready');
    } catch (reason) {
      setWorkspaceError(reason instanceof Error ? reason.message : String(reason));
      setWorkspaceStatus('error');
    }
  }, [authenticated, openProject]);

  useEffect(() => {
    if (authenticated) void initializeWorkspace();
  }, [authenticated, initializeWorkspace]);

  // Autosave timer
  useEffect(() => {
    if (!activeProject || gitManaged) return;
    if (currentWorkflow.id === bootstrapWorkflow.current.id) return;

    const persistedProcessKey = currentWorkflow.documentId
      ? persistedProcessKeys.current.get(currentWorkflow.documentId)
      : undefined;
    const workflowToSave = persistedProcessKey && currentWorkflow.processKey !== persistedProcessKey
      ? { ...currentWorkflow, processKey: persistedProcessKey }
      : currentWorkflow;
    const fingerprint = workflowFingerprint(workflowToSave);

    if (persistedFingerprint.current.get(currentWorkflow.id) === fingerprint) return;
    if (failedAutosaveFingerprint.current.get(currentWorkflow.id) === fingerprint) return;

    const timer = window.setTimeout(() => {
      if (!currentWorkflow.documentId && creatingWorkflowIds.current.has(currentWorkflow.id)) return;
      if (!currentWorkflow.documentId) creatingWorkflowIds.current.add(currentWorkflow.id);

      const save = currentWorkflow.documentId
        ? ProjectAPI.saveDocument(activeProject.id, workflowToSave)
        : ProjectAPI.createDocument(
            activeProject.id,
            workflowToSave,
            workflowToSave.description || '',
            {
              folderId: workflowToSave.folderId ?? processesRootId.current ?? null,
              fileName: workflowToSave.fileName ?? null,
            }
          );

      saves.current.running += 1;
      save.then((saved) => {
        const persistedId = saved.id;
        persistedFingerprint.current.set(persistedId, fingerprint);
        failedAutosaveFingerprint.current.delete(currentWorkflow.id);
        persistedProcessKeys.current.set(persistedId, saved.processKey);

        if (persistedId !== currentWorkflow.id && histories.current.has(currentWorkflow.id)) {
          histories.current.set(persistedId, histories.current.get(currentWorkflow.id)!);
          histories.current.delete(currentWorkflow.id);
        }
        setWorkflows((items) =>
          items.map((item) =>
            item.id === currentWorkflow.id
              ? {
                  ...item,
                  id: persistedId,
                  documentId: persistedId,
                  revision: saved.revision,
                  processKey: saved.processKey,
                  updatedAt: saved.updatedAt,
                }
              : item
          )
        );
        if (!currentWorkflow.documentId) {
          setActiveWorkflowId((id) => (id === currentWorkflow.id ? persistedId : id));
        }
        setTreeRefreshKey((val) => val + 1);
      }).catch((err) => {
        failedAutosaveFingerprint.current.set(currentWorkflow.id, fingerprint);
        console.error('Autosave failed:', err);
        // A commit may have changed the file first: ask now instead of at the next poll.
        if (gitTwoWay) void refreshGitLink();
      }).finally(() => {
        saves.current.running -= 1;
        saves.current.finished += 1;
        creatingWorkflowIds.current.delete(currentWorkflow.id);
      });
    }, 800);

    return () => window.clearTimeout(timer);
  }, [activeProject, currentWorkflow, gitManaged, gitTwoWay, refreshGitLink]);

  /**
   * Records `before` → `after` as an undo step of document `id`. Edits of the
   * same `kind` in quick succession merge into one step; without a kind every
   * edit is its own step.
   */
  const recordHistory = useCallback((id: string, before: WorkflowFile, after: WorkflowFile, kind?: string) => {
    const now = Date.now();
    const current = histories.current.get(id) ?? emptyHistory();
    const next = recordEdit(current, before, after, kind ?? `edit-${now}-${Math.random()}`, now);
    if (next !== current) {
      histories.current.set(id, next);
      setHistoryVersion((value) => value + 1);
    }
  }, []);

  /**
   * Applies an edit to the active process document. `kind` groups rapid edits
   * of the same thing (a drag, typing in one field) into one undo step; `null`
   * applies the edit without recording it (for example the automatic first
   * layout of a newly opened process).
   */
  const updateActiveWorkflow = useCallback((updater: (wf: WorkflowFile) => WorkflowFile, kind?: string | null) => {
    if (gitManaged) return;
    let targetId: string | undefined = activeWorkflowId;
    if (!targetId || !workflows.some((wf) => wf.id === targetId)) {
      const refId = materializedDraftId.current;
      targetId = refId && workflows.some((wf) => wf.id === refId) ? refId : undefined;
    }
    if (!targetId) {
      const draftId = `draft-${Date.now()}`;
      materializedDraftId.current = draftId;
      setActiveWorkflowId(draftId);
      const draft = {
        ...updater({ ...bootstrapWorkflow.current, folderId: processesRootId.current }),
        id: draftId,
      };
      setWorkflows((prev) => [draft, ...prev.filter((item) => !item.id.startsWith('draft-'))]);
      return;
    }
    const before = workflows.find((wf) => wf.id === targetId);
    if (before && kind !== null) recordHistory(targetId, before, updater(before), kind);
    // Opening a process lays it out; that alone is no change to commit. The layout is saved with the next edit.
    if (before && kind === null && gitTwoWay
      && persistedFingerprint.current.get(targetId) === workflowFingerprint(before)) {
      persistedFingerprint.current.set(targetId, workflowFingerprint(updater(before)));
    }
    setWorkflows((prev) => prev.map((wf) => (wf.id === targetId ? updater(wf) : wf)));
  }, [activeWorkflowId, workflows, recordHistory, gitManaged, gitTwoWay]);

  /**
   * Replaces a whole process document as one undo step (the YAML editor's apply, an applied AI
   * draft). Returns false when the document is not open.
   */
  const replaceWorkflow = useCallback((id: string, after: WorkflowFile): boolean => {
    const before = workflows.find((wf) => wf.id === id);
    if (!before || gitManaged) return false;
    recordHistory(id, before, after);
    setWorkflows((prev) => prev.map((wf) => (wf.id === id ? after : wf)));
    return true;
  }, [workflows, recordHistory, gitManaged]);

  const stepHistory = useCallback((direction: 'undo' | 'redo') => {
    const target = workflows.find((wf) => wf.id === currentWorkflow.id);
    if (!target) return;
    const history = histories.current.get(target.id);
    if (!history) return;
    const step = direction === 'undo' ? undoEdit(history, target) : redoEdit(history, target);
    if (!step) return;
    histories.current.set(target.id, step.history);
    setHistoryVersion((value) => value + 1);
    setWorkflows((prev) => prev.map((wf) => (wf.id === target.id ? withContent(wf, step.content) : wf)));
  }, [workflows, currentWorkflow.id]);

  const undo = useCallback(() => stepHistory('undo'), [stepHistory]);
  const redo = useCallback(() => stepHistory('redo'), [stepHistory]);
  void historyVersion; // re-render when the history changes
  const activeHistory = histories.current.get(currentWorkflow.id);
  const canUndo = !gitManaged && (activeHistory?.past.length ?? 0) > 0;
  const canRedo = !gitManaged && (activeHistory?.future.length ?? 0) > 0;

  return {
    workflows,
    setWorkflows,
    activeWorkflowId,
    setActiveWorkflowId,
    currentWorkflow,
    projects,
    setProjects,
    activeProject,
    showProjects,
    setShowProjects,
    treeRefreshKey,
    setTreeRefreshKey,
    openProject,
    updateActiveWorkflow,
    recordHistory,
    replaceWorkflow,
    undo,
    redo,
    canUndo,
    canRedo,
    processesRootId,
    persistedProcessKeys,
    workspaceStatus,
    workspaceError,
    gitLink,
    setGitLink,
    refreshGitLink,
    gitManaged,
    overtakenEdits,
    retryWorkspace: initializeWorkspace,
  };
}
