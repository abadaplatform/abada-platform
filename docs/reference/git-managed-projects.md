# Git-managed projects (Git sync G3)

Status: implemented on `dev` for 1.3.0 (roadmap M6, step G3,
`docs/development/m6-task-specs.md`). Off by default and per project: a project
that is not linked behaves exactly as before. Flyway `V48`.

An owner can link one project to one branch of a Git repository. From then on
the branch is the source: the engine pulls each new commit, imports the
[project folder](project-folder.md) and deploys its processes with the commit
SHA. The project's files are read-only in Studio and over the API. Unlinking
returns the project to normal editing, with the files it has at that moment.

Only plain Git is used, so GitHub, GitLab, Gitea and Forgejo work the same way,
hosted or self-hosted, with or without Internet access. The engine reads the
branch and never pushes. One repository holds one project, at its root.

## What a synchronization does

1. **Check.** Every `pollIntervalSeconds` (60 to 86,400, 300 by default), or at
   once after a webhook or "Sync now", the engine asks the server which commit
   the branch points at. Nothing else happens when it has not moved.
2. **Download.** The commit is fetched without its history into a temporary
   directory that is removed afterwards. Only the six project folders and
   root-level files are read; symbolic links and submodules are ignored, and a
   Git LFS pointer is refused. This runs outside any transaction.
3. **Import and deploy, in one transaction.** Every file is validated as a save
   would validate it, the project's files become those of the commit, and every
   active process is deployed, called processes first. An unchanged process
   gets no new version. A new version records the repository, branch and commit
   (`source`, as in [`api-v1.md`](api-v1.md#deployment-source-git-commit)) with
   `git-sync` as its author.

Unlike a manual import, a synchronization makes the project **the same as the
branch**: a file removed from the branch is removed from the project (a
process document is archived; its deployed versions stay, so running instances
finish and it can still be started), and a file edited by hand needs no
fingerprint in `abada.project.yaml`. The manifest is still read for
descriptions, kinds and empty folders. A tool server written by hand needs
`kind: TOOL_SERVER` in the manifest, otherwise it is a generic resource.

**A commit that fails changes nothing.** One invalid file, or a process that
cannot be deployed, refuses the whole commit: no file and no version changes,
and the link shows the commit and each error. The same commit is not tried
again until the branch moves or someone chooses "Sync now". A server that does
not answer is not a refused commit: the engine keeps trying, waiting longer
each time, up to an hour.

**The first synchronization is guarded.** If a file in Studio is missing from
the branch or differs from it, the synchronization stops and lists those files.
Export the project and commit it, or link again with `replaceExisting: true` to
accept the branch's content. A file written by hand can differ without an edit:
in a project that is not linked, Studio saves the automatic layout of a process
the first time it opens it. Linking to another repository or branch is guarded
in the same way. A branch that holds no Abada project is always refused.

## Read-only, and what stays possible

In a Git-managed project, creating, saving, renaming, moving, archiving,
deleting, importing and deploying files answer `409 GIT_MANAGED_PROJECT` with
the repository, branch and commit in `details`. This is enforced by the engine,
also for `POST /api/v1/processes/deploy` when the default project is linked.
Everything else works as before: starting instances, tasks, operations, export,
members, tool credentials, Insight policy and rollback.

**Rollback** ([E16](runtime-semantics.md)) stays available as an emergency
action. The link then reports the process under `drift`: its current version is
not the one the branch deployed. The rollback stands until a commit changes
that process's own file; commits about other files leave it in place. Rolling
forward to the branch's version, or a commit that restores the version in
service, also ends the drift.

**Insight proposals** are not adopted in place. When the policy is satisfied
the proposal becomes `APPROVED`, and
`GET /api/v1/projects/{projectId}/insight/proposals/{proposalId}/patch` gives a
patch to apply in the repository with `git apply`. When a synchronization
deploys that exact source, the proposal becomes `ADOPTED` with that version.

## HTTP API

| Method | Path (under `/api/v1/projects/{projectId}`) | Role | Notes |
| --- | --- | --- | --- |
| `GET` | `/git-link` | any project member | `{ "linked": false }` when the project is not linked |
| `PUT` | `/git-link` | `OWNER` and the deployment authority | links, or changes the link; contacts the server before it answers |
| `DELETE` | `/git-link` | `OWNER` | unlinks, `204` |
| `POST` | `/git-link/sync` | `OWNER` or `MAINTAINER`, and the deployment authority | checks now, and tries a refused commit again, `202` |
| `POST` | `/git-link/webhook-secret` | `OWNER` | replaces the webhook secret |
| `POST` | `/api/v1/git-webhooks/{webhookId}` | the webhook secret | `202`, or `401` |

The deployment authority is `process:deploy`, the deployer role or an
administrator, because a link deploys what the branch holds.

```json
{
  "repository": "https://git.example.com/team/loans.git",
  "branch": "main",
  "authType": "HTTPS_TOKEN",
  "username": "abada",
  "secret": "…",
  "pollIntervalSeconds": 300,
  "replaceExisting": false
}
```

`authType` is `NONE` (a public repository), `HTTPS_TOKEN` or `SSH_KEY` (with an
`ssh://` or `git@host:path` URL and an unencrypted Ed25519, ECDSA or RSA
private key in `secret`). Read access is enough. Leaving `secret` out keeps the
stored one, for the same repository only.

The answer carries `status` (`PENDING`, `SYNCING`, `SYNCED`, `FAILED`),
`commit`, `commitMessage`, `syncedAt`, `checkedAt`, `error` (`message`,
`commit`, `at`), `drift`, `secretHint`, `hostKeyFingerprint` and `webhookPath`.
`webhookSecret` appears only when the link is created and when the secret is
replaced. A server that refuses or does not answer is `400 GIT_REMOTE_FAILED`.

## Webhook

A webhook is optional: it only makes a push visible sooner. The body is never
interpreted, so a push event of any Git server works. A call is accepted with
the secret in `X-Gitlab-Token`, or with an HMAC-SHA256 of the body in
`X-Hub-Signature-256`, `X-Gitea-Signature` or `X-Forgejo-Signature`. It can only
bring the next check forward; what is deployed always comes from the repository
the owner linked. An unknown address and a wrong secret get the same `401`.

## Security

- The token, the deploy key and the webhook secret are encrypted with
  `ABADA_ENCRYPTION_KEY` like tool credentials, never returned and never logged
  or audited. Only the last characters of the token are shown.
- Credentials in the repository URL are refused, HTTP redirects are not
  followed, and a stored secret is never sent to another repository.
- The SSH server key seen when the project is linked is recorded, and its
  fingerprint shown. A different key later stops the synchronization until an
  owner saves the deploy key again. Compare the fingerprint with your server's.
- Linking lets a project owner make the engine connect to a host they choose.
  Restrict it with `ABADA_GIT_ALLOWED_HOSTS` where the engine can reach
  internal services.
- Whoever can push to the branch can deploy: protect it, and require reviews
  there. Links, relinks, unlinks, new webhook secrets and synchronizations are
  in the administration audit trail (`project.git.link`, `project.git.unlink`,
  `project.git.webhook.rotate`, `project.git.sync`).

## Configuration

| Variable | Default | Meaning |
| --- | --- | --- |
| `ABADA_GIT_ALLOWED_SCHEMES` | `https,ssh` | Add `http` only for a server without TLS on a network you trust |
| `ABADA_GIT_ALLOWED_HOSTS` | empty (every host) | Host names projects may link to, comma-separated |
| `ABADA_GIT_FETCH_TIMEOUT` | `2m` | Longest download |
| `ABADA_GIT_MAX_DOWNLOAD_BYTES` | `268435456` | Largest download; the unpacked project keeps the import limits |

A server with a private certificate authority needs that authority in the
engine's Java trust store. The links live in PostgreSQL: any engine replica can
do a check, one replica at a time per project, under a lease that another
replica takes over after a crash.
