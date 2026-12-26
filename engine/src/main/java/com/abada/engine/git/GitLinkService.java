package com.abada.engine.git;

import com.abada.engine.api.ApiErrorCode;
import com.abada.engine.api.ApiException;
import com.abada.engine.audit.AdminAuditActions;
import com.abada.engine.audit.AdminAuditDetails;
import com.abada.engine.audit.AdminAuditRecorder;
import com.abada.engine.core.versioning.DeploymentSource;
import com.abada.engine.persistence.entity.ProcessDefinitionEntity;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.AuthType;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.ErrorKind;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.Mode;
import com.abada.engine.persistence.entity.ProjectMemberEntity.Role;
import com.abada.engine.persistence.entity.ProjectProcessDocumentEntity;
import com.abada.engine.persistence.repository.ProcessDefinitionRepository;
import com.abada.engine.persistence.repository.ProjectGitLinkRepository;
import com.abada.engine.persistence.repository.ProjectProcessDocumentRepository;
import com.abada.engine.persistence.repository.ProjectRepository;
import com.abada.engine.project.ProjectAccessService;
import com.abada.engine.project.ProjectArchiveService;
import com.abada.engine.security.AesEncryption;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.jgit.lib.Repository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Links a project to a Git branch and back (G3). The link is opt-in, per
 * project and owned by its owners; removing it returns the project to normal
 * editing with the files it has. Secrets are write-only: people see a hint.
 */
@Service
public class GitLinkService {
    public static final int DEFAULT_POLL_SECONDS = 300;
    static final int MIN_POLL_SECONDS = 60;
    static final int MAX_POLL_SECONDS = 86_400;
    static final int MAX_SECRET_BYTES = 16 * 1024;
    static final long MAX_WEBHOOK_BYTES = 25L * 1024 * 1024;

    public enum Status { PENDING, SYNCING, SYNCED, FAILED, CONFLICT }

    /** What an owner asks for. An omitted secret keeps the stored one while the repository stays the same. */
    public record LinkRequest(String repository, String branch, AuthType authType, String username, String secret,
            Integer pollIntervalSeconds, Boolean replaceExisting, Mode mode) {
        @Override
        public String toString() {
            return "LinkRequest[" + repository + "#" + branch + ", " + authType + ", secret=****]";
        }
    }

    public record SyncError(ErrorKind kind, String message, String commit, Instant at) {}

    /** Changes made in Studio that are not in the branch yet, and when they become a commit. */
    public record Pending(Instant since, Instant commitAt, List<String> editors) {}

    public enum Side { STUDIO, GIT }

    /** The version to keep of each file changed on both sides. */
    public record ResolveRequest(Map<String, Side> files) {}

    /** A process whose current version is not the one the branch deployed, for example after a rollback. */
    public record Drift(String processKey, int deployedVersion, Integer rollbackOf, String deployedBy) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record GitLink(boolean linked, String repository, String branch, AuthType authType, String username,
            String secretHint, String hostKeyFingerprint, Integer pollIntervalSeconds, String webhookPath,
            String webhookSecret, Status status, String commit, String commitMessage, Instant syncedAt,
            Instant checkedAt, SyncError error, List<Drift> drift, String linkedBy, Instant linkedAt, Mode mode,
            Pending pending, List<String> conflicts) {
        static GitLink none() {
            return new GitLink(false, null, null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null);
        }

        @Override
        public String toString() {
            return "GitLink[" + repository + "#" + branch + ", " + status + "]";
        }
    }

    private final ProjectGitLinkRepository links;
    private final ProjectRepository projects;
    private final ProjectProcessDocumentRepository documents;
    private final ProcessDefinitionRepository definitions;
    private final ProjectAccessService access;
    private final AesEncryption encryption;
    private final GitRemoteClient remotes;
    private final AdminAuditRecorder audit;
    private final TransactionTemplate transactions;
    private final ProjectArchiveService archives;
    private final GitProperties properties;
    private final SecureRandom random = new SecureRandom();

    public GitLinkService(ProjectGitLinkRepository links, ProjectRepository projects,
            ProjectProcessDocumentRepository documents, ProcessDefinitionRepository definitions,
            ProjectAccessService access, AesEncryption encryption, GitRemoteClient remotes, AdminAuditRecorder audit,
            TransactionTemplate transactions, ProjectArchiveService archives, GitProperties properties) {
        this.links = links;
        this.projects = projects;
        this.documents = documents;
        this.definitions = definitions;
        this.access = access;
        this.encryption = encryption;
        this.remotes = remotes;
        this.audit = audit;
        this.transactions = transactions;
        this.archives = archives;
        this.properties = properties;
    }

    @Transactional(readOnly = true)
    public GitLink get(String projectId) {
        access.requireVisible(projectId);
        return links.findById(projectId).map(link -> describe(link, null)).orElseGet(GitLink::none);
    }

    /**
     * Links the project, or changes its link. The branch is read once first, outside any transaction, so a wrong
     * URL, branch or credential is refused here and the project stays as it was. An empty repository gets the branch
     * when Studio may write to it; a branch missing among others may be a typing error and is refused.
     */
    public GitLink link(String projectId, LinkRequest request) {
        ProjectGitLinkEntity existing = transactions.execute(status -> {
            access.requireActive(projectId, Role.OWNER);
            return links.findById(projectId).orElse(null);
        });
        if (request == null) throw invalid("Request body is required");
        String repository = text(request.repository(), "repository");
        String branch = text(request.branch(), "branch");
        // The rules of a recorded deployment source: no credential in the URL, bounded, no control characters.
        DeploymentSource.of(repository, branch, "0000000");
        if (!Repository.isValidRefName("refs/heads/" + branch)) throw invalid("branch is not a valid Git branch name");
        remotes.requireAllowed(repository);
        AuthType auth = request.authType() == null ? AuthType.NONE : request.authType();
        boolean ssh = remotes.isSsh(repository);
        if (ssh != (auth == AuthType.SSH_KEY)) {
            throw invalid(ssh ? "An SSH repository URL needs authType SSH_KEY"
                    : "A deploy key needs an SSH repository URL, such as git@host:org/repo.git");
        }
        int poll = request.pollIntervalSeconds() == null ? DEFAULT_POLL_SECONDS : request.pollIntervalSeconds();
        if (poll < MIN_POLL_SECONDS || poll > MAX_POLL_SECONDS) {
            throw invalid("pollIntervalSeconds must be between " + MIN_POLL_SECONDS + " and " + MAX_POLL_SECONDS);
        }
        String username = request.username() == null || request.username().isBlank() ? null : request.username().strip();
        if (username != null && username.length() > 255) throw invalid("username is longer than 255 characters");
        boolean sameRepository = existing != null && existing.getRepository().equals(repository);
        String secret = secret(request, auth, existing, sameRepository);
        Mode mode = request.mode() != null ? request.mode() : existing != null ? existing.getMode() : Mode.READ_ONLY;
        if (mode == Mode.TWO_WAY && auth == AuthType.NONE) {
            throw invalid("Sending the changes made in Studio needs a token or a deploy key that may write");
        }

        GitRemoteClient.Head head;
        boolean branchCreated = false;
        try {
            // A new link accepts the server key it sees; saving the credential again accepts a changed one.
            boolean keepHostKey = sameRepository && blank(request.secret());
            GitRemoteClient.Remote remote = new GitRemoteClient.Remote(repository, branch, auth, username, secret,
                    keepHostKey ? existing.getSshHostKey() : null);
            try {
                head = remotes.head(remote);
            } catch (GitEmptyRepositoryException exception) {
                if (mode != Mode.TWO_WAY) throw exception;
                head = remotes.createBranch(remote, access.identity().username());
                branchCreated = true;
            }
            if (mode == Mode.TWO_WAY && !branchCreated) {
                remotes.requireWritable(new GitRemoteClient.Remote(repository, branch, auth, username, secret,
                        head.hostKey()));
            }
        } catch (GitRemoteException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.GIT_REMOTE_FAILED, exception.getMessage());
        } catch (GitPushMovedException exception) {
            throw new ApiException(HttpStatus.CONFLICT, ApiErrorCode.CONCURRENT_MODIFICATION,
                    "Somebody else pushed to the empty repository at the same time. Link the project again");
        }
        GitRemoteClient.Head linked = head;
        boolean created = branchCreated;
        // A branch created just now has no content that could replace Studio's.
        boolean replaceExisting = Boolean.TRUE.equals(request.replaceExisting()) && !created;
        return transactions.execute(status -> save(projectId, repository, branch, auth, username, secret, poll,
                replaceExisting, mode, linked, created));
    }

    private String secret(LinkRequest request, AuthType auth, ProjectGitLinkEntity existing, boolean sameRepository) {
        if (auth == AuthType.NONE) return null;
        if (!blank(request.secret())) {
            String value = request.secret().strip();
            if (value.getBytes(StandardCharsets.UTF_8).length > MAX_SECRET_BYTES) {
                throw invalid("secret exceeds " + MAX_SECRET_BYTES / 1024 + " KiB");
            }
            if (auth == AuthType.SSH_KEY) GitRemoteClient.requireUsableKey(value);
            return value;
        }
        // A stored secret is never sent to a repository it was not given for.
        if (sameRepository && existing.getAuthType() == auth && existing.getSecretEnc() != null) {
            return encryption.decrypt(existing.getSecretEnc());
        }
        throw invalid(auth == AuthType.SSH_KEY ? "secret must hold the private deploy key"
                : "secret must hold the access token");
    }

    private GitLink save(String projectId, String repository, String branch, AuthType auth, String username,
            String secret, int poll, boolean replaceExisting, Mode mode, GitRemoteClient.Head head,
            boolean branchCreated) {
        access.requireActive(projectId, Role.OWNER);
        projects.findByIdForUpdate(projectId);
        ProjectGitLinkEntity link = links.findForUpdate(projectId).orElse(null);
        Instant now = Instant.now();
        boolean created = link == null;
        String webhookSecret = null;
        if (created) {
            link = new ProjectGitLinkEntity();
            link.setProjectId(projectId);
            link.setWebhookId(UUID.randomUUID().toString());
            webhookSecret = newWebhookSecret();
            link.setWebhookSecretEnc(encryption.encrypt(webhookSecret));
            link.setLinkedBy(access.identity().username());
            link.setCreatedAt(now);
        }
        String beforeRepository = link.getRepository();
        String beforeBranch = link.getBranch();
        boolean followsAnother = !repository.equals(beforeRepository) || !branch.equals(beforeBranch);
        if (!created && link.getMode() == Mode.TWO_WAY && mode == Mode.READ_ONLY && !followsAnother
                && link.getEditedAt() != null) {
            throw new ApiException(HttpStatus.CONFLICT, ApiErrorCode.CONCURRENT_MODIFICATION,
                    "Changes made in Studio are not in the branch yet. Synchronize first, then make Studio read-only");
        }
        link.setMode(mode);
        link.setRepository(repository);
        link.setBranch(branch);
        link.setAuthType(auth);
        link.setUsername(username);
        link.setSecretEnc(secret == null ? null : encryption.encrypt(secret));
        link.setSecretHint(secret == null || auth == AuthType.SSH_KEY ? null
                : secret.length() > 8 ? "****" + secret.substring(secret.length() - 4) : "****");
        link.setSshHostKey(head.hostKey());
        link.setPollIntervalSeconds(poll);
        if (followsAnother || branchCreated) {
            // Another branch, or one that starts again from nothing, is a new source: its first synchronisation
            // asks again before it replaces anything.
            link.setLastCommit(null);
            link.setLastCommitMessage(null);
            link.setLastSyncedAt(null);
            link.setSyncState(null);
            link.setFirstEditedAt(null);
            link.setEditedAt(null);
            link.setEditedBy(null);
        }
        link.setReplaceExisting(replaceExisting);
        link.setLastError(null);
        link.setLastErrorAt(null);
        link.setLastErrorKind(null);
        link.setConflicts(null);
        link.setFailedCommit(null);
        link.setAttempts(0);
        link.setNextCheckAt(now);
        // A check running with the previous settings loses its lease and writes nothing.
        link.setLeaseOwner(null);
        link.setLeaseExpiresAt(null);
        link.setUpdatedAt(now);
        links.save(link);
        audit.recordSuccess(AdminAuditActions.PROJECT_GIT_LINK, AdminAuditActions.TARGET_PROJECT, projectId, projectId,
                AdminAuditDetails.create().put("created", created)
                        .change("repository", beforeRepository, repository).change("branch", beforeBranch, branch)
                        .put("authType", auth).put("mode", mode).put("pollIntervalSeconds", poll)
                        .put("replaceExisting", replaceExisting)
                        .put("branchCreated", branchCreated ? true : null));
        return describe(link, webhookSecret);
    }

    /** Returns the project to normal editing. Files, versions and running instances stay as they are. */
    @Transactional
    public void unlink(String projectId) {
        access.requireActive(projectId, Role.OWNER);
        ProjectGitLinkEntity link = links.findForUpdate(projectId).orElseThrow(GitLinkService::notLinked);
        links.delete(link);
        audit.recordSuccess(AdminAuditActions.PROJECT_GIT_UNLINK, AdminAuditActions.TARGET_PROJECT, projectId,
                projectId, AdminAuditDetails.create().put("repository", link.getRepository())
                        .put("branch", link.getBranch()).put("commit", link.getLastCommit()));
    }

    /** Asks for a check now; a commit that failed is tried again. */
    @Transactional
    public GitLink requestSync(String projectId) {
        access.requireActive(projectId, Role.OWNER, Role.MAINTAINER);
        ProjectGitLinkEntity link = links.findForUpdate(projectId).orElseThrow(GitLinkService::notLinked);
        link.setCheckRequested(true);
        link.setRetryFailed(true);
        link.setNextCheckAt(Instant.now());
        return describe(links.save(link), null);
    }

    /**
     * Chooses between Studio and the branch for each file changed on both sides, then synchronizes. The choice holds
     * for the content seen in the conflict: a file that changes again meanwhile is asked about again.
     */
    @Transactional
    public GitLink resolve(String projectId, ResolveRequest request) {
        access.requireActive(projectId, Role.OWNER, Role.MAINTAINER);
        ProjectGitLinkEntity link = links.findForUpdate(projectId).orElseThrow(GitLinkService::notLinked);
        List<GitSyncState.Conflict> conflicts = GitSyncState.conflicts(link.getConflicts());
        if (conflicts.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, ApiErrorCode.CONCURRENT_MODIFICATION,
                    "There is no conflict to resolve any more");
        }
        Map<String, Side> choices = request == null || request.files() == null ? Map.of() : request.files();
        Set<String> asked = conflicts.stream().map(GitSyncState.Conflict::path).collect(Collectors.toSet());
        if (!choices.keySet().equals(asked) || choices.values().stream().anyMatch(Objects::isNull)) {
            throw invalid("Choose STUDIO or GIT for each of these files: " + String.join(", ", new TreeSet<>(asked)));
        }
        GitSyncState state = GitSyncState.parse(link.getSyncState());
        Map<String, String> fingerprints = archives.state(projectId).fingerprints();
        for (GitSyncState.Conflict conflict : conflicts) {
            // Agreeing on one side's present content leaves only the other side's change.
            GitSyncState.Side before = state.side(conflict.path());
            state.files().put(conflict.path(), choices.get(conflict.path()) == Side.STUDIO
                    ? new GitSyncState.Side(conflict.git(), before.studio())
                    : new GitSyncState.Side(before.git(), fingerprints.get(conflict.path())));
        }
        link.setSyncState(GitSyncState.write(state));
        link.setConflicts(null);
        link.setLastError(null);
        link.setLastErrorAt(null);
        link.setLastErrorKind(null);
        link.setCheckRequested(true);
        link.setRetryFailed(true);
        link.setNextCheckAt(Instant.now());
        audit.recordSuccess(AdminAuditActions.PROJECT_GIT_RESOLVE, AdminAuditActions.TARGET_PROJECT, projectId,
                projectId, AdminAuditDetails.create().put("commit", link.getFailedCommit())
                        .put("files", choices.entrySet().stream().map(choice -> choice.getKey() + ": "
                                + choice.getValue()).sorted().toList()));
        return describe(links.save(link), null);
    }

    /** A new webhook secret, shown once; the previous one stops working at once. */
    @Transactional
    public GitLink rotateWebhookSecret(String projectId) {
        access.requireActive(projectId, Role.OWNER);
        ProjectGitLinkEntity link = links.findForUpdate(projectId).orElseThrow(GitLinkService::notLinked);
        String secret = newWebhookSecret();
        link.setWebhookSecretEnc(encryption.encrypt(secret));
        link.setUpdatedAt(Instant.now());
        audit.recordSuccess(AdminAuditActions.PROJECT_GIT_WEBHOOK_ROTATE, AdminAuditActions.TARGET_PROJECT, projectId,
                projectId, null);
        return describe(links.save(link), secret);
    }

    /**
     * A push notification. The body is only authenticated, never interpreted: the engine asks the repository itself
     * what the branch holds. {@code signatures} are hexadecimal HMAC-SHA256 values (GitHub, Gitea, Forgejo),
     * {@code token} is the secret itself (GitLab).
     *
     * @return false when the link does not exist or the call is not authentic
     */
    public boolean webhook(String webhookId, List<String> signatures, String token, InputStream body)
            throws IOException {
        ProjectGitLinkEntity link = links.findByWebhookId(webhookId).orElse(null);
        if (link == null) return false;
        String secret = encryption.decrypt(link.getWebhookSecretEnc());
        boolean authentic = !blank(token) && MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                secret.getBytes(StandardCharsets.UTF_8));
        if (!authentic && !signatures.isEmpty()) {
            byte[] expected = hmac(secret, body);
            authentic = signatures.stream().anyMatch(signature -> matches(expected, signature));
        }
        if (!authentic) return false;
        transactions.executeWithoutResult(status -> links.requestCheck(link.getProjectId(), Instant.now()));
        return true;
    }

    private static boolean matches(byte[] expected, String signature) {
        String hex = signature.strip();
        if (hex.startsWith("sha256=")) hex = hex.substring("sha256=".length());
        try {
            return MessageDigest.isEqual(expected, HexFormat.of().parseHex(hex));
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static byte[] hmac(String secret, InputStream body) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] buffer = new byte[8192];
            long total = 0;
            int read;
            while ((read = body.read(buffer)) > 0) {
                total += read;
                if (total > MAX_WEBHOOK_BYTES) {
                    throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, ApiErrorCode.INVALID_REQUEST,
                            "The webhook payload is too large");
                }
                mac.update(buffer, 0, read);
            }
            return mac.doFinal();
        } catch (java.security.GeneralSecurityException exception) {
            throw new IllegalStateException("HmacSHA256 unavailable", exception);
        }
    }

    private String newWebhookSecret() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private GitLink describe(ProjectGitLinkEntity link, String webhookSecret) {
        Status status = link.getLeaseExpiresAt() != null && link.getLeaseExpiresAt().isAfter(Instant.now())
                || link.isRetryFailed() ? Status.SYNCING
                : link.getLastErrorKind() == ErrorKind.CONFLICT ? Status.CONFLICT
                : link.getLastError() != null ? Status.FAILED
                : link.getLastCommit() == null ? Status.PENDING : Status.SYNCED;
        SyncError error = link.getLastError() == null ? null
                : new SyncError(link.getLastErrorKind(), link.getLastError(), link.getFailedCommit(), link.getLastErrorAt());
        return new GitLink(true, link.getRepository(), link.getBranch(), link.getAuthType(), link.getUsername(),
                link.getSecretHint(), GitRemoteClient.fingerprint(link.getSshHostKey()),
                link.getPollIntervalSeconds(), "/api/v1/git-webhooks/" + link.getWebhookId(), webhookSecret, status,
                link.getLastCommit(), link.getLastCommitMessage(), link.getLastSyncedAt(), link.getLastCheckedAt(),
                error, drift(link), link.getLinkedBy(), link.getCreatedAt(), link.getMode(), pending(link),
                GitSyncState.conflicts(link.getConflicts()).stream().map(GitSyncState.Conflict::path).toList());
    }

    private Pending pending(ProjectGitLinkEntity link) {
        if (link.getEditedAt() == null) return null;
        return new Pending(link.getFirstEditedAt(), properties.commitDue(link),
                link.getEditedBy() == null ? List.of() : List.of(link.getEditedBy().split("\n")));
    }

    private List<Drift> drift(ProjectGitLinkEntity link) {
        if (link.getLastCommit() == null) return List.of();
        List<Drift> drift = new ArrayList<>();
        for (ProjectProcessDocumentEntity document : documents.findByProjectIdOrderByProcessKeyAsc(
                link.getProjectId())) {
            if (document.getStatus() != ProjectProcessDocumentEntity.Status.ACTIVE) continue;
            ProcessDefinitionEntity current = definitions.findFirstByProjectIdAndProcessKeyOrderByVersionDesc(
                    link.getProjectId(), document.getProcessKey()).orElse(null);
            if (current == null || Objects.equals(current.getChecksum(), document.getLastDeployedChecksum())) continue;
            drift.add(new Drift(document.getProcessKey(), current.getVersion(), current.getRollbackOf(),
                    current.getDeployedBy()));
        }
        return drift;
    }

    private static String text(String value, String field) {
        if (blank(value)) throw invalid(field + " is required");
        return value.strip();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static ApiException notLinked() {
        return new ApiException(HttpStatus.NOT_FOUND, ApiErrorCode.RESOURCE_NOT_FOUND,
                "This project is not linked to a Git repository");
    }

    private static ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.INVALID_REQUEST, message);
    }
}
