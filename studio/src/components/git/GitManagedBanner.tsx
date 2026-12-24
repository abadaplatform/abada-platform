import React, { useState } from 'react';
import { AlertTriangle, GitBranch, Loader2, RefreshCw, Settings2 } from 'lucide-react';
import { GitLink, GitLinkAPI } from '@/api/gitLink';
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

/**
 * Shown on every view of a Git-managed project (G3): which repository and commit it follows, why its files are
 * read-only, the last refused commit, and any process whose deployed version is not the branch's.
 */
export const GitManagedBanner: React.FC<GitManagedBannerProps> = ({ projectId, link, onChange, onOpenSettings }) => {
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);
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
          <strong className="font-semibold text-linen">Managed by Git</strong>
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
        <span>Read-only here: change the files in the repository.</span>
        <span className="ml-auto flex items-center gap-3">
          <button type="button" onClick={() => void sync()} disabled={working}
            className="inline-flex items-center gap-1 hover:text-linen disabled:opacity-60">
            {working ? <Loader2 className="h-3 w-3 animate-spin" /> : <RefreshCw className="h-3 w-3" />}
            {working ? 'Synchronizing…' : 'Sync now'}
          </button>
          <button type="button" onClick={onOpenSettings} className="inline-flex items-center gap-1 hover:text-linen">
            <Settings2 className="h-3 w-3" /> Git settings
          </button>
        </span>
      </div>
      {failure && <p role="alert" className="mt-1 text-desert-rose">{failure}</p>}
      {link.error && (
        <div role="alert" className="mt-1 flex items-start gap-2 text-desert-rose">
          <AlertTriangle className="mt-0.5 h-3 w-3 shrink-0" aria-hidden="true" />
          <div className="min-w-0">
            <p>{link.error.commit
              ? <>Commit <span className="font-mono">{link.error.commit.slice(0, 7)}</span> was refused; nothing of it is deployed.</>
              : 'The repository could not be read; Abada keeps trying.'}</p>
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
                , not the version in the branch, until a commit changes this process.
              </li>
            ))}
          </ul>
        </div>
      )}
    </section>
  );
};
