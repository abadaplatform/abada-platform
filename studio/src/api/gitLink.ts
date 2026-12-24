import { config } from '@/config/runtime';
import { apiError, authenticatedFetch } from '@/api/authenticatedFetch';

/** Git sync: a project that follows a branch (G3) and, in both directions, sends Studio's changes to it (G4). */
export type GitSyncMode = 'READ_ONLY' | 'TWO_WAY';
export type GitSide = 'STUDIO' | 'GIT';
export type GitAuthType = 'NONE' | 'HTTPS_TOKEN' | 'SSH_KEY';

export interface GitDrift {
  processKey: string;
  deployedVersion: number;
  rollbackOf?: number;
  deployedBy?: string;
}

export interface GitLink {
  linked: boolean;
  mode?: GitSyncMode;
  repository?: string;
  branch?: string;
  authType?: GitAuthType;
  username?: string;
  /** The last characters of the stored credential; the credential itself never comes back. */
  secretHint?: string;
  hostKeyFingerprint?: string;
  pollIntervalSeconds?: number;
  webhookPath?: string;
  /** Only in the answer that creates the link or renews the secret. */
  webhookSecret?: string;
  status?: 'PENDING' | 'SYNCING' | 'SYNCED' | 'FAILED' | 'CONFLICT';
  commit?: string;
  commitMessage?: string;
  syncedAt?: string;
  checkedAt?: string;
  error?: { kind?: 'UNREACHABLE' | 'REFUSED' | 'PUSH' | 'CONFLICT'; message: string; commit?: string; at?: string };
  /** Changes made in Studio that are not in the branch yet. */
  pending?: { since: string; commitAt: string; editors: string[] };
  /** Files changed both in Studio and in the branch: nothing is synchronized until a side is chosen. */
  conflicts?: string[];
  drift?: GitDrift[];
  linkedBy?: string;
  linkedAt?: string;
}

export interface GitLinkRequest {
  mode: GitSyncMode;
  repository: string;
  branch: string;
  authType: GitAuthType;
  username?: string;
  /** Left out to keep the stored credential of the same repository. */
  secret?: string;
  pollIntervalSeconds: number;
  /** Lets the first synchronization overwrite or remove what Studio holds. */
  replaceExisting: boolean;
}

const url = (projectId: string, path = '') => `${config.apiUrl}/v1/projects/${projectId}/git-link${path}`;

const call = async (projectId: string, path: string, init?: RequestInit): Promise<Response> => {
  const response = await authenticatedFetch(url(projectId, path), init);
  if (!response.ok) throw await apiError(response);
  return response;
};

export class GitLinkAPI {
  static async get(projectId: string): Promise<GitLink> {
    return (await call(projectId, '')).json();
  }

  /** Links or relinks; the engine contacts the Git server before it answers. */
  static async link(projectId: string, request: GitLinkRequest): Promise<GitLink> {
    return (await call(projectId, '', {
      method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(request),
    })).json();
  }

  static async unlink(projectId: string): Promise<void> {
    await call(projectId, '', { method: 'DELETE' });
  }

  static async sync(projectId: string): Promise<GitLink> {
    return (await call(projectId, '/sync', { method: 'POST' })).json();
  }

  /** Keeps the version of Studio or of the branch, for each file in conflict. */
  static async resolve(projectId: string, files: Record<string, GitSide>): Promise<GitLink> {
    return (await call(projectId, '/resolve', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ files }),
    })).json();
  }

  static async rotateWebhookSecret(projectId: string): Promise<GitLink> {
    return (await call(projectId, '/webhook-secret', { method: 'POST' })).json();
  }
}
