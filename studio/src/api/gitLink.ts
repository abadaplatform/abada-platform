import { config } from '@/config/runtime';
import { apiError, authenticatedFetch } from '@/api/authenticatedFetch';

/** Git sync G3: a project that follows a branch of a repository. */
export type GitAuthType = 'NONE' | 'HTTPS_TOKEN' | 'SSH_KEY';

export interface GitDrift {
  processKey: string;
  deployedVersion: number;
  rollbackOf?: number;
  deployedBy?: string;
}

export interface GitLink {
  linked: boolean;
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
  status?: 'PENDING' | 'SYNCING' | 'SYNCED' | 'FAILED';
  commit?: string;
  commitMessage?: string;
  syncedAt?: string;
  checkedAt?: string;
  error?: { message: string; commit?: string; at?: string };
  drift?: GitDrift[];
  linkedBy?: string;
  linkedAt?: string;
}

export interface GitLinkRequest {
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

  static async rotateWebhookSecret(projectId: string): Promise<GitLink> {
    return (await call(projectId, '/webhook-secret', { method: 'POST' })).json();
  }
}
