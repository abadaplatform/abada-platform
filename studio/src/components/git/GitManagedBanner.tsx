import React, { useState } from 'react';
import { AlertTriangle, ArrowLeftRight, GitBranch, Loader2, RefreshCw, Settings2 } from 'lucide-react';
import { GitLink, GitLinkAPI, GitSide } from '@/api/gitLink';
import { commitUrl } from '@/lib/git/commitUrl';
import { formatWhen } from '@/lib/run/instanceFormat';

interface GitManagedBannerProps {
  projectId: string;
  link: GitLink;
  onChange: (link: GitLink) => void;
  onOpenSettings: () => void;
}

/** `https://host/org/repo.git` and `git@host:org/repo.git` as `host/org/repo`. */
const shortRepository = (repository: string): string => repository
  .replace(/^[a-z]+:\/\//, '').replace(/^[^@/]+@/, '').replace(/^([^/:]+):(?!\d+\/)/, '$1/').replace(/\.git$/, '');

const noticeKey = (projectId: string) => `abada.studio.gitNotice.${projectId}`;

const names = (people: string[]): string => people.length < 2 ? people[0] ?? 'Studio'
  : `${people.slice(0, -1).join(', ')} and ${people[people.length - 1]}`;

const errorTitle = (error: NonNullable<GitLink['error']>): React.ReactNode => {
  if (error.kind === 'PUSH') return 'Git did not accept the changes made in Studio. They stay here, and Abada keeps trying to send them.';
  if (!error.commit) return 'The repository could not be read; Abada keeps trying.';
  return <>Commit <span className="font-mono">{error.commit.slice(0, 7)}</span> was refused; nothing of it is deployed.</>;
};

/** Files changed on both sides: nothing moves in either direction until each has a chosen version (G4). */
const Conflicts: React.FC<{ projectId: string; files: string[]; branch: string; onChange: (link: GitLink) => void }> = ({
  projectId, files, branch, onChange,
}) => {
  const [choices, setChoices] = useState<Record<string, GitSide>>({});
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);

  const apply = async () => {
    setBusy(true); setFailure(null);
    try {
      onChange(await GitLinkAPI.resolve(projectId, Object.fromEntries(files.map((file) => [file, choices[file]]))));
    } catch (reason) {
      setFailure(reason instanceof Error ? reason.message : String(reason));
    } finally {
      setBusy(false);
    }
  };

  return (
    <form role="alert" aria-label="Git conflict" onSubmit={(event) => { event.preventDefault(); void apply(); }}
      className="mt-1.5 rounded-lg border border-saffron/40 bg-charcoal p-3">
      <p className="flex items-start gap-2 text-saffron">
        <AlertTriangle className="mt-0.5 h-3 w-3 shrink-0" aria-hidden="true" />
        {files.length === 1 ? 'This file was' : 'These files were'} changed both in Studio and on {branch}. Synchronization waits
        until you choose the version to keep; the other one is replaced.
      </p>
      <ul className="mt-2 max-h-40 space-y-1 overflow-auto">
        {files.map((file) => (
          <li key={file}>
            <fieldset className="flex flex-wrap items-center gap-x-4 gap-y-1">
              <legend className="float-left mr-2 font-mono text-linen">{file}</legend>
              {(['STUDIO', 'GIT'] as const).map((side) => (
                <label key={side} className="inline-flex items-center gap-1.5">
                  <input type="radio" name={`conflict-${file}`} checked={choices[file] === side}
                    onChange={() => setChoices((current) => ({ ...current, [file]: side }))} />
                  {side === 'STUDIO' ? 'Keep Studio' : 'Keep Git'}
                </label>
              ))}
            </fieldset>
          </li>
        ))}
      </ul>
      {failure && <p className="mt-2 text-desert-rose">{failure}</p>}
      <button type="submit" disabled={busy || files.some((file) => !choices[file])}
        className="mt-2 rounded-lg bg-saffron px-3 py-1 font-semibold text-charcoal disabled:opacity-50">
        Keep these versions
      </button>
    </form>
  );
};

/**
 * Shown on every view of a project linked to Git: which repository and commit it follows, and what editing here means.
 * Read-only (G3), the files are changed in the repository. Two-way (G4), every change becomes a commit by itself, so
 * the banner always says so, along with what is not sent yet, a refused push and the conflicts to decide.
 */
export const GitManagedBanner: React.FC<GitManagedBannerProps> = ({ projectId, link, onChange, onOpenSettings }) => {
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);
  const twoWay = link.mode === 'TWO_WAY';
  const [explained, setExplained] = useState(() => localStorage.getItem(noticeKey(projectId)) === 'seen');
  const conflicts = link.conflicts ?? [];
  const drift = link.drift ?? [];
  const page = link.commit ? commitUrl(link.repository ?? null, link.commit) : null;
  const working = busy || link.status === 'PENDING' || link.status === 'SYNCING';

  const sync = async () => {
    setBusy(true);
    try {
      onChange(await GitLinkAPI.sync(projectId));
      setFailure(null);
    } catch (reason) {
      setFailure(reason instanceof Error ? reason.message : String(reason));
    } finally {
      setBusy(false);
    }
  };

  return (
    <section aria-label="Git-managed project" className="shrink-0 border-b border-hairline bg-mocha-strip px-4 py-1.5 text-[11px] text-sand">
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
        <GitBranch className="h-3.5 w-3.5 shrink-0 text-amethyst" aria-hidden="true" />
        <span>
          <strong className="font-semibold text-linen">{twoWay ? 'Synchronized with Git' : 'Managed by Git'}</strong>
          {' · '}<span className="font-mono text-linen" title={link.repository}>{shortRepository(link.repository ?? '')}</span>
          {' on '}<span className="font-mono text-linen">{link.branch}</span>
          {link.commit && <>
            {' at '}
            {page
              ? <a href={page} target="_blank" rel="noreferrer noopener" title={link.commitMessage}
                  className="font-mono text-amethyst hover:underline">{link.commit.slice(0, 7)}</a>
              : <span className="font-mono text-linen" title={link.commitMessage}>{link.commit.slice(0, 7)}</span>}
          </>}
          {link.syncedAt && ` · ${formatWhen(link.syncedAt)}`}
        </span>
        {twoWay
          ? <span className="inline-flex items-center gap-1.5 rounded-full bg-amethyst/15 px-2 py-0.5 font-semibold text-linen">
              <ArrowLeftRight className="h-3 w-3 text-amethyst" aria-hidden="true" />
              Your changes here are committed to {link.branch} automatically
            </span>
          : <span>Read-only here: change the files in the repository.</span>}
        <span className="ml-auto flex items-center gap-3">
          <button type="button" onClick={() => void sync()} disabled={working}
            className="inline-flex items-center gap-1 hover:text-linen disabled:opacity-60">
            {working ? <Loader2 className="h-3 w-3 animate-spin" /> : <RefreshCw className="h-3 w-3" />}
            {working ? 'Synchronizing…' : link.pending ? 'Commit now' : 'Sync now'}
          </button>
          <button type="button" onClick={onOpenSettings} className="inline-flex items-center gap-1 hover:text-linen">
            <Settings2 className="h-3 w-3" /> Git settings
          </button>
        </span>
      </div>
      {twoWay && !explained && (
        <div role="note" className="mt-1.5 flex flex-wrap items-center gap-x-4 gap-y-2 rounded-lg border border-amethyst/40 bg-charcoal px-3 py-2">
          <p className="min-w-0 flex-1 basis-80">
            This project and its repository change together. What you edit, add, move or remove here becomes a commit in your name
            on <span className="font-mono text-linen">{link.branch}</span>, seen by everyone who uses the repository. It goes live
            only when you deploy it. A commit pushed from elsewhere shows up here and is deployed.
          </p>
          <button type="button" onClick={() => { localStorage.setItem(noticeKey(projectId), 'seen'); setExplained(true); }}
            className="rounded-lg bg-amethyst px-3 py-1 font-semibold text-charcoal">Understood</button>
        </div>
      )}
      {link.pending && conflicts.length === 0 && (
        <p role="status" className="mt-1">
          Changes by <span className="text-linen">{names(link.pending.editors)}</span> are not in Git yet
          {link.error ? '.' : ': they are committed once editing pauses.'}
        </p>
      )}
      {failure && <p role="alert" className="mt-1 text-desert-rose">{failure}</p>}
      {conflicts.length > 0 && <Conflicts key={conflicts.join('\n')} projectId={projectId} files={conflicts}
        branch={link.branch ?? ''} onChange={onChange} />}
      {link.error && conflicts.length === 0 && (
        <div role="alert" className="mt-1 flex items-start gap-2 text-desert-rose">
          <AlertTriangle className="mt-0.5 h-3 w-3 shrink-0" aria-hidden="true" />
          <div className="min-w-0">
            <p>{errorTitle(link.error)}</p>
            <pre className="max-h-24 overflow-auto whitespace-pre-wrap font-sans">{link.error.message}</pre>
          </div>
        </div>
      )}
      {drift.length > 0 && (
        <div role="status" className="mt-1 flex items-start gap-2 text-saffron">
          <AlertTriangle className="mt-0.5 h-3 w-3 shrink-0" aria-hidden="true" />
          <ul>
            {drift.map((item) => (
              <li key={item.processKey}>
                <span className="font-mono">{item.processKey}</span> runs v{item.deployedVersion}
                {item.rollbackOf ? ` (rolled back to v${item.rollbackOf}${item.deployedBy ? ` by ${item.deployedBy}` : ''})` : ''}
                , not the version in the branch, until {twoWay ? 'you deploy it again or ' : ''}a commit changes this process.
              </li>
            ))}
          </ul>
        </div>
      )}
    </section>
  );
};
