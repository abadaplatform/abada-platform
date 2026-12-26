# Git-managed projects (Git sync G3 and G4)

Status: implemented on `dev` for 1.3.0 (roadmap M6, steps G3 and G4,
`docs/development/m6-task-specs.md`). Off by default and per project: a project
that is not linked behaves exactly as before. Flyway `V48` and `V49`.

An owner can link one project to one branch of a Git repository. From then on
the branch is the source: the engine pulls each new commit, imports the
[project folder](project-folder.md) and deploys its processes with the commit
SHA. Unlinking returns the project to normal editing, with the files it has at
that moment.

The link has a `mode`:

| Mode | In Studio and over the API | Credential |
| --- | --- | --- |
| `READ_ONLY` (the API default) | the project's files are read-only; Git is the only place to change them | read access |
| `TWO_WAY` (preselected in Studio) | the files are edited as usual, and each change becomes a commit of the branch by itself | read and write access |

Only plain Git is used, so GitHub, GitLab, Gitea and Forgejo work the same way,
hosted or self-hosted, with or without Internet access. A `READ_ONLY` link never
pushes. One repository holds one project, at its root.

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

Unlike a manual import, a `READ_ONLY` synchronization makes the project **the same as
the branch**: a file removed from the branch is removed from the project (a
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

## Two-way synchronization

With `TWO_WAY`, the same check also sends what changed in Studio.

**When a commit is made.** Every saved change (a process, a form, a file, a
folder, a rename, a move, a removal, an import) waits until nobody has edited
the project for 30 seconds, and at most 5 minutes after the first change, so an
editing session gives a few commits and not one for each keystroke. "Sync now"
sends at once. The link shows what waits under `pending` (`since`, `commitAt`,
`editors`). The engine sends within a few seconds of `commitAt`.

**What the commit holds.** Only the files that changed, on top of the branch's
head, plus the regenerated `abada.project.yaml`; every other file of the
repository stays as it is. The author is the last person who edited, the others
are `Co-authored-by`, and the committer is `Abada Studio`. Names are Abada user
names with the address `<user>@abada.invalid`: a person's e-mail address is
never written in a repository. A push is never forced. When the branch moved in
between, the engine first takes in the new commits and then sends.

Studio writes a process from its model: comments and formatting of a
hand-written `.apl.yaml` file are not kept once that process is edited there.
Opening a process changes nothing.

**A commit from Studio is not a deployment.** What was edited in Studio goes
live when a person deploys it, as in any other project. The deployed version
gets its commit SHA once the commit that holds its source is in the branch. A
commit pushed from elsewhere is still deployed by itself, except for a process
with changes made in Studio and not deployed yet: that one waits for a person.
An engine linked to the same branch in `READ_ONLY`, for example in production,
deploys the commits of Studio like any others. Give it another branch, and
merge into it, to review them first.

**Changes on both sides** are compared file by file with the content of the
last synchronization. Different files are simply combined. When the same file
changed in Studio and in the branch, nothing moves in either direction: the
status is `CONFLICT`, `conflicts` lists the files, and
`POST …/git-link/resolve` takes the side to keep for each of them. The choice
holds for the content of that moment; a file that changes again is asked about
again. The manifest is generated and never in conflict.

**The first synchronization** adds the files found on one side only to the
other. A file present on both with different content is a conflict.
`replaceExisting: true` takes the branch's content and removes what the branch
does not have.

**An empty repository**, as one just created on the Git server, gets its branch
when it is linked: the engine pushes a first commit without files, named
"Initial commit" and authored by the person who links, and the first
synchronization then sends the project. `replaceExisting` has no effect there,
since the branch holds nothing to take. This happens only while linking, only in
`TWO_WAY`, and only when the repository has no branch and no tag. In a repository
that holds something, a branch that does not exist is refused, because its name
may be mistyped. A `READ_ONLY` link never writes, so it needs a branch with a
project in it.

**When the server refuses the push** (a protected branch, a token that lost its
write access), `error.kind` is `PUSH`, the changes stay in Studio and in
`pending`, and the engine tries again, waiting longer each time. Commits of the
branch still come in. Abada opens no pull request: link a branch it may push
to, and merge from there if your main branch is protected.

Going back from `TWO_WAY` to `READ_ONLY` is refused (`409`) while changes wait
to be sent. Unlinking leaves them in Studio, uncommitted.

## Read-only, and what stays possible

In a `READ_ONLY` project, creating, saving, renaming, moving, archiving,
deleting, importing and deploying files answer `409 GIT_MANAGED_PROJECT` with
the repository, branch and commit in `details`. This is enforced by the engine,
also for `POST /api/v1/processes/deploy` when the default project is linked
(in both modes: that call deploys a source the project's files do not hold).
Everything else works as before: starting instances, tasks, operations, export,
members, tool credentials, Insight policy and rollback.

**Rollback** ([E16](runtime-semantics.md)) stays available as an emergency
action. The link then reports the process under `drift`: its current version is
not the one the branch deployed. The rollback stands until a commit changes
that process's own file; commits about other files leave it in place. Rolling
forward to the branch's version, or a commit that restores the version in
service, also ends the drift.

**Insight proposals**, in both modes, are not adopted in place. When the policy is satisfied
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
| `POST` | `/git-link/resolve` | `OWNER` or `MAINTAINER`, and the deployment authority | `{ "files": { "processes/loan.apl.yaml": "STUDIO" } }`, `STUDIO` or `GIT` for every file in `conflicts`, `202` |
| `POST` | `/git-link/webhook-secret` | `OWNER` | replaces the webhook secret |
| `POST` | `/api/v1/git-webhooks/{webhookId}` | the webhook secret | `202`, or `401` |

The deployment authority is `process:deploy`, the deployer role or an
administrator, because a link deploys what the branch holds.

```json
{
  "repository": "https://git.example.com/team/loans.git",
  "branch": "main",
  "mode": "TWO_WAY",
  "authType": "HTTPS_TOKEN",
  "username": "abada",
  "secret": "…",
  "pollIntervalSeconds": 300,
  "replaceExisting": false
}
```

`authType` is `NONE` (a public repository), `HTTPS_TOKEN` or `SSH_KEY` (with an
`ssh://` or `git@host:path` URL and an unencrypted Ed25519, ECDSA or RSA
private key in `secret`). `TWO_WAY` needs a credential, and its write access is
checked before the link is saved. Leaving `mode` out keeps the current one, or
`READ_ONLY` for a new link. Leaving `secret` out keeps the
stored one, for the same repository only.

The answer carries `status` (`PENDING`, `SYNCING`, `SYNCED`, `FAILED`,
`CONFLICT`), `mode`, `commit`, `commitMessage`, `syncedAt`, `checkedAt`, `error`
(`kind`: `UNREACHABLE`, `REFUSED`, `PUSH` or `CONFLICT`; `message`, `commit`,
`at`), `pending`, `conflicts`, `drift`, `secretHint`, `hostKeyFingerprint` and `webhookPath`.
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
  there. In `TWO_WAY`, whoever may edit the project in Studio writes in the
  repository with the link's credential: give that credential access to this
  repository only, and link a branch that needs no review.
- Links, relinks, unlinks, new webhook secrets and synchronizations are
  in the administration audit trail (`project.git.link`, `project.git.unlink`,
  `project.git.webhook.rotate`, `project.git.sync`), like the commits sent, with
  their editors, and the choices made in a conflict (`project.git.push`,
  `project.git.resolve`).

## Configuration

| Variable | Default | Meaning |
| --- | --- | --- |
| `ABADA_GIT_ALLOWED_SCHEMES` | `https,ssh` | Add `http` only for a server without TLS on a network you trust |
| `ABADA_GIT_ALLOWED_HOSTS` | empty (every host) | Host names projects may link to, comma-separated |
| `ABADA_GIT_FETCH_TIMEOUT` | `2m` | Longest download |
| `ABADA_GIT_MAX_DOWNLOAD_BYTES` | `268435456` | Largest download; the unpacked project keeps the import limits |
| `ABADA_GIT_COMMIT_QUIET` | `30s` | Two-way: how long nobody edits before a commit is made |
| `ABADA_GIT_COMMIT_MAX_WAIT` | `5m` | Two-way: the longest a change waits for its commit |

A server with a private certificate authority needs that authority in the
engine's Java trust store. The links live in PostgreSQL: any engine replica can
do a check, one replica at a time per project, under a lease that another
replica takes over after a crash.
