import React, { useState } from 'react';
import { Copy, KeyRound, Loader2, Unlink } from 'lucide-react';
import { GitAuthType, GitLink, GitLinkAPI, GitSyncMode } from '@/api/gitLink';
import { config } from '@/config/runtime';

interface GitLinkPanelProps {
  projectId: string;
  link: GitLink;
  /** Project owner; the engine still enforces it. */
  canManage: boolean;
  onChange: (link: GitLink) => void;
}

const INPUT = 'mt-1 w-full rounded-lg border border-hairline bg-charcoal px-3 py-2 text-linen';
const INTERVALS: [number, string][] = [
  [60, 'Every minute'], [300, 'Every 5 minutes'], [900, 'Every 15 minutes'], [3600, 'Every hour'], [86400, 'Every day'],
];

const isSsh = (repository: string): boolean =>
  /^ssh:\/\//i.test(repository) || (!repository.includes('://') && /^[^/\s]+@?[^/\s]*:/.test(repository));

const Copyable: React.FC<{ label: string; value: string }> = ({ label, value }) => (
  <div>
    <span className="text-[10px] text-sand">{label}</span>
    <div className="mt-1 flex items-center gap-2">
      <code aria-label={label} className="min-w-0 flex-1 break-all rounded-lg border border-hairline bg-charcoal px-2 py-1.5 font-mono text-[11px] text-linen">{value}</code>
      <button type="button" aria-label={`Copy ${label.toLowerCase()}`} title="Copy"
        onClick={() => void navigator.clipboard?.writeText(value)} className="p-1 text-sand hover:text-linen">
        <Copy className="h-3.5 w-3.5" />
      </button>
    </div>
  </div>
);

/** Links a project to a branch, read-only (G3) or both ways (G4), shows the webhook to configure, and unlinks. */
export const GitLinkPanel: React.FC<GitLinkPanelProps> = ({ projectId, link, canManage, onChange }) => {
  const [mode, setMode] = useState<GitSyncMode>(link.linked ? link.mode ?? 'READ_ONLY' : 'TWO_WAY');
  const [repository, setRepository] = useState(link.repository ?? '');
  const [branch, setBranch] = useState(link.branch ?? 'main');
  const [httpsAuth, setHttpsAuth] = useState<GitAuthType>(link.authType === 'NONE' ? 'NONE' : 'HTTPS_TOKEN');
  const [username, setUsername] = useState(link.username ?? '');
  const [secret, setSecret] = useState('');
  const [interval, setPollInterval] = useState(link.pollIntervalSeconds ?? 300);
  const [replaceExisting, setReplaceExisting] = useState(false);
  const [webhookSecret, setWebhookSecret] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  if (!canManage) {
    return <p className="text-sm text-sand">
      {link.linked
        ? `This project follows ${link.branch} of ${link.repository}. Only project owners can change the link.`
        : 'Only project owners can link a project to a Git branch.'}
    </p>;
  }

  const ssh = isSsh(repository.trim());
  const twoWay = mode === 'TWO_WAY';
  const authType: GitAuthType = ssh ? 'SSH_KEY' : twoWay ? 'HTTPS_TOKEN' : httpsAuth;
  const sameTarget = link.linked && repository.trim() === link.repository && branch.trim() === link.branch;
  const keepsSecret = link.linked && repository.trim() === link.repository && authType === link.authType && !!link.secretHint;

  const guard = async (operation: () => Promise<void>) => {
    setBusy(true); setError('');
    try { await operation(); } catch (reason) { setError(reason instanceof Error ? reason.message : String(reason)); }
    finally { setBusy(false); }
  };

  const accept = (next: GitLink) => {
    if (next.webhookSecret) setWebhookSecret(next.webhookSecret);
    onChange({ ...next, webhookSecret: undefined });
  };

  const save = () => guard(async () => {
    accept(await GitLinkAPI.link(projectId, {
      repository: repository.trim(), branch: branch.trim(), mode, authType,
      ...(authType === 'HTTPS_TOKEN' && username.trim() ? { username: username.trim() } : {}),
      ...(authType !== 'NONE' && secret ? { secret } : {}),
      pollIntervalSeconds: interval, replaceExisting: !sameTarget && replaceExisting,
    }));
    setSecret('');
    setReplaceExisting(false);
  });

  const unlink = () => {
    const consequence = link.mode === 'TWO_WAY'
      ? `Its files stay as they are. Changes made here are no longer committed${link.pending ? ', including those not sent yet' : ''}, and new pushes are no longer deployed.`
      : 'Its files stay as they are and can be edited in Studio again. New pushes are no longer deployed.';
    if (!window.confirm(`Unlink this project from Git?\n\n${consequence}`)) return;
    void guard(async () => {
      await GitLinkAPI.unlink(projectId);
      setWebhookSecret(null);
      onChange({ linked: false });
    });
  };

  const rotate = () => {
    if (!window.confirm('Create a new webhook secret?\n\nThe current one stops working at once: set the new one in your Git server.')) return;
    void guard(async () => accept(await GitLinkAPI.rotateWebhookSecret(projectId)));
  };

  return (
    <div className="max-w-xl space-y-4">
      <p className="text-xs text-sand">
        Keeps this project and a branch of your repository the same. Each push is validated, then deployed with its commit.
        GitHub, GitLab, Gitea and Forgejo work the same way, hosted or self-hosted.
      </p>
      {error && <p role="alert" className="whitespace-pre-wrap rounded-lg border border-desert-rose/30 bg-desert-rose/10 p-3 text-xs text-desert-rose">{error}</p>}

      <form className="space-y-4" onSubmit={(event) => { event.preventDefault(); void save(); }}>
        <fieldset className="space-y-2">
          <legend className="mb-1 text-xs text-sand">Where the project is changed</legend>
          {([
            ['TWO_WAY', 'In Studio and in Git', 'What you change here is committed to the branch automatically, and goes live when you deploy it. The token or key must be allowed to write.'],
            ['READ_ONLY', 'In Git only', 'The project is read-only in Studio. Reading the repository is enough.'],
          ] as const).map(([value, title, detail]) => (
            <label key={value} className={`flex cursor-pointer items-start gap-2 rounded-lg border p-3 text-xs ${mode === value ? 'border-amethyst bg-amethyst/10' : 'border-hairline'}`}>
              <input type="radio" name="git-sync-mode" checked={mode === value} onChange={() => setMode(value)} className="mt-0.5" />
              <span><strong className="block font-semibold text-linen">{title}</strong><span className="text-sand">{detail}</span></span>
            </label>
          ))}
        </fieldset>
        <label className="block text-xs text-sand">Repository URL
          <input value={repository} onChange={(event) => setRepository(event.target.value)} spellCheck={false}
            placeholder="https://git.example.com/team/loans.git or git@git.example.com:team/loans.git" className={`${INPUT} font-mono`} />
        </label>
        <div className="grid grid-cols-2 gap-3">
          <label className="block text-xs text-sand">Branch
            <input value={branch} onChange={(event) => setBranch(event.target.value)} spellCheck={false} className={`${INPUT} font-mono`} />
          </label>
          <label className="block text-xs text-sand">Check for new commits
            <select value={interval} onChange={(event) => setPollInterval(Number(event.target.value))} className={INPUT}>
              {!INTERVALS.some(([seconds]) => seconds === interval) && <option value={interval}>Every {interval} seconds</option>}
              {INTERVALS.map(([seconds, label]) => <option key={seconds} value={seconds}>{label}</option>)}
            </select>
          </label>
        </div>
        {!sameTarget && (
          <p className="text-[11px] text-sand">{twoWay
            ? 'A new, empty repository is fine: the branch is created when you link it, then this project is sent.'
            : 'The branch must already exist and hold an Abada project.'}</p>
        )}
        {!ssh && (
          <div className="grid grid-cols-2 gap-3">
            <label className="block text-xs text-sand">Access
              <select value={authType} disabled={twoWay} onChange={(event) => setHttpsAuth(event.target.value as GitAuthType)} className={INPUT}>
                <option value="HTTPS_TOKEN">Access token</option>
                <option value="NONE">Public repository</option>
              </select>
            </label>
            {authType === 'HTTPS_TOKEN' && (
              <label className="block text-xs text-sand">User name (optional)
                <input value={username} onChange={(event) => setUsername(event.target.value)} autoComplete="off" className={INPUT} />
              </label>
            )}
          </div>
        )}
        {authType === 'HTTPS_TOKEN' && (
          <label className="block text-xs text-sand">Access token ({twoWay ? 'needs read and write access to the repository' : 'read access to the repository is enough'})
            <input type="password" value={secret} onChange={(event) => setSecret(event.target.value)} autoComplete="new-password"
              placeholder={keepsSecret ? `Stored: ${link.secretHint}. Leave empty to keep it.` : ''} className={`${INPUT} font-mono`} />
          </label>
        )}
        {authType === 'SSH_KEY' && (
          <label className="block text-xs text-sand">Private deploy key ({twoWay ? 'needs write access' : 'read-only is enough'})
            <textarea rows={4} value={secret} onChange={(event) => setSecret(event.target.value)} spellCheck={false} autoComplete="off"
              placeholder={keepsSecret ? 'A key is stored. Leave empty to keep it.' : '-----BEGIN OPENSSH PRIVATE KEY-----'}
              className={`${INPUT} font-mono text-[11px]`} />
          </label>
        )}
        {link.linked && link.hostKeyFingerprint && (
          <p className="text-[11px] text-sand">
            SSH server key accepted: <code className="break-all font-mono text-linen">{link.hostKeyFingerprint}</code>. To accept a new
            one, paste the deploy key again and save.
          </p>
        )}
        {!sameTarget && (
          <label className="flex items-start gap-2 text-xs text-sand">
            <input type="checkbox" checked={replaceExisting} onChange={(event) => setReplaceExisting(event.target.checked)} className="mt-0.5" />
            <span>Replace what Studio holds with the branch. Without this, {twoWay
              ? 'files found on one side only are added to the other, and you choose the version to keep of each file that differs.'
              : 'the first synchronization stops if a file of this project is missing from the branch or differs from it, and lists those files.'}</span>
          </label>
        )}
        <button type="submit" disabled={busy || !repository.trim() || !branch.trim() || (authType !== 'NONE' && !secret && !keepsSecret)}
          className="inline-flex items-center gap-2 rounded-lg bg-saffron px-4 py-2 text-xs font-semibold text-charcoal disabled:opacity-50">
          {busy && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
          {link.linked ? 'Save' : 'Link project'}
        </button>
      </form>

      {link.linked && link.webhookPath && (
        <section aria-label="Webhook" className="space-y-3 rounded-xl border border-hairline p-4">
          <h3 className="text-xs font-semibold text-linen">Webhook (optional)</h3>
          <p className="text-[11px] text-sand">
            Add a push webhook with this address and secret in your Git server to deploy a push at once instead of at the next check.
          </p>
          <Copyable label="Webhook URL" value={new URL(link.webhookPath, new URL(config.apiUrl, window.location.href)).href} />
          {webhookSecret
            ? <><Copyable label="Webhook secret" value={webhookSecret} />
                <p className="text-[11px] text-saffron">Copy the secret now: it is not shown again.</p></>
            : <button type="button" disabled={busy} onClick={rotate} className="inline-flex items-center gap-1 text-[11px] text-amethyst hover:underline">
                <KeyRound className="h-3 w-3" /> Create a new secret
              </button>}
        </section>
      )}

      {link.linked && (
        <button type="button" disabled={busy} onClick={unlink}
          className="inline-flex items-center gap-2 rounded-lg border border-desert-rose/40 px-4 py-2 text-xs font-semibold text-desert-rose hover:bg-desert-rose/10 disabled:opacity-50">
          <Unlink className="h-3.5 w-3.5" /> Unlink from Git
        </button>
      )}
    </div>
  );
};
