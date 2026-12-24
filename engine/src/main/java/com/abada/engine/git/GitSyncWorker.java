package com.abada.engine.git;

import com.abada.engine.api.ApiException;
import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.bpmn.compatibility.BpmnValidationIssue;
import com.abada.engine.bpmn.compatibility.ValidationSeverity;
import com.abada.engine.core.exception.ProcessEngineException;
import com.abada.engine.lifecycle.WorkDrain;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.ErrorKind;
import com.abada.engine.persistence.repository.ProjectGitLinkRepository;
import com.abada.engine.security.AesEncryption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps Git-managed projects at the head of their branch (G3). A replica
 * claims a due link with {@code SKIP LOCKED} and a lease, reads the repository
 * outside any transaction, then {@link GitCommitApplier} applies the commit
 * only while the lease is still held. A crash leaves the lease to expire and
 * the commit is read again, so applying is safe to repeat.
 *
 * <p>A commit that is refused is not tried again until the branch moves or
 * somebody asks; a server that does not answer is, with a growing delay.
 */
@Component
public class GitSyncWorker {
    private static final Logger log = LoggerFactory.getLogger(GitSyncWorker.class);
    static final Duration LEASE = Duration.ofMinutes(10);
    private static final int CONCURRENT = 2;
    private static final int MAX_ERROR = 4000;
    private static final int MAX_ISSUES = 10;

    /** SENT: changes made in Studio became a commit. CONFLICT: a file changed on both sides. */
    public enum Outcome { UNCHANGED, APPLIED, SENT, REFUSED, CONFLICT, UNREACHABLE, LOST }

    private final ProjectGitLinkRepository links;
    private final GitRemoteClient remotes;
    private final GitCommitApplier applier;
    private final GitStudioCommits studio;
    private final GitProperties properties;
    private final AesEncryption encryption;
    private final TransactionTemplate transactions;
    private final WorkDrain drain;
    private final boolean enabled;
    private final String owner = "git-" + UUID.randomUUID();
    private final Semaphore slots = new Semaphore(CONCURRENT);

    public GitSyncWorker(ProjectGitLinkRepository links, GitRemoteClient remotes, GitCommitApplier applier,
            GitStudioCommits studio, GitProperties properties, AesEncryption encryption, TransactionTemplate transactions, WorkDrain drain,
            @Value("${abada.git.sync.enabled:true}") boolean enabled) {
        this.links = links;
        this.remotes = remotes;
        this.applier = applier;
        this.studio = studio;
        this.properties = properties;
        this.encryption = encryption;
        this.transactions = transactions;
        this.drain = drain;
        this.enabled = enabled;
        drain.onShutdownRelease("git-links", () -> {
            if (slots.availablePermits() == CONCURRENT) return 0; // every check finished and gave its lease back
            Integer released = transactions.execute(status -> links.releaseLeases(owner));
            return released == null ? 0 : released;
        });
    }

    /** A slow Git server must not hold the shared scheduler thread, so each check runs on its own. */
    @Scheduled(fixedDelayString = "${abada.git.tick-ms:5000}", initialDelayString = "${abada.git.tick-ms:5000}")
    public void tick() {
        if (!enabled) return;
        while (slots.tryAcquire()) {
            ProjectGitLinkEntity claimed = null;
            boolean entered = drain.tryEnter();
            try {
                if (entered) claimed = claim(Instant.now(), owner);
            } catch (RuntimeException exception) {
                log.warn("git_sync_claim_failed reason={}", exception.getMessage());
            }
            if (claimed == null) {
                if (entered) drain.exit();
                slots.release();
                return;
            }
            ProjectGitLinkEntity link = claimed;
            Thread.ofVirtual().name("abada-git-" + link.getProjectId()).start(() -> {
                try {
                    check(link, owner);
                } catch (RuntimeException exception) {
                    log.warn("git_sync_failed project={}", link.getProjectId(), exception);
                } finally {
                    drain.exit();
                    slots.release();
                }
            });
        }
    }

    /** Checks one due link on this thread, as a given replica; null when none is due. For tests. */
    public Outcome runOnce(String replica) {
        ProjectGitLinkEntity link = claim(Instant.now(), replica);
        return link == null ? null : check(link, replica);
    }

    ProjectGitLinkEntity claim(Instant now, String replica) {
        return transactions.execute(status -> {
            List<ProjectGitLinkEntity> due = links.claimDue(now, 1);
            if (due.isEmpty()) return null;
            ProjectGitLinkEntity link = due.getFirst();
            link.setLeaseOwner(replica);
            link.setLeaseExpiresAt(now.plus(LEASE));
            link.setCheckRequested(false);
            return links.save(link);
        });
    }

    Outcome check(ProjectGitLinkEntity link, String replica) {
        String projectId = link.getProjectId();
        String commit = null;
        try {
            GitRemoteClient.Remote remote = new GitRemoteClient.Remote(link.getRepository(), link.getBranch(),
                    link.getAuthType(), link.getUsername(),
                    link.getSecretEnc() == null ? null : encryption.decrypt(link.getSecretEnc()),
                    link.getSshHostKey());
            commit = remotes.head(remote).commit();
            if (commit.equals(link.getLastCommit())) {
                return send(link, replica, remote, commit, Outcome.UNCHANGED);
            }
            // An edit in Studio may be what settles a refused commit or a conflict.
            boolean editedSince = link.getEditedAt() != null && link.getLastErrorAt() != null
                    && link.getEditedAt().isAfter(link.getLastErrorAt());
            if (commit.equals(link.getFailedCommit()) && !link.isRetryFailed() && !editedSince) {
                finish(projectId, replica, row -> row.setAttempts(0));
                return Outcome.UNCHANGED;
            }
            GitRemoteClient.Checkout checkout = remotes.fetch(remote);
            commit = checkout.commit();
            GitCommitApplier.Applied applied = applier.apply(projectId, replica, checkout);
            log.info("git_commit_applied project={} commit={} deployed={} kept_rolled_back={}", projectId, commit,
                    applied.deployed().size(), applied.keptRolledBack().size());
            return send(link, replica, remote, commit, Outcome.APPLIED);
        } catch (GitPushMovedException exception) {
            // Somebody pushed in the meantime: read the branch again at once, then send on top of it.
            finish(projectId, replica, row -> {
                clearError(row);
                row.setCheckRequested(true);
            });
            return Outcome.UNCHANGED;
        } catch (GitConflictException exception) {
            String head = commit;
            finish(projectId, replica, row -> {
                recordError(row, ErrorKind.CONFLICT, exception.getMessage());
                row.setConflicts(GitSyncState.write(exception.conflicts()));
                row.setFailedCommit(head);
                row.setAttempts(0);
            });
            log.info("git_sync_conflict project={} commit={} files={}", projectId, head, exception.conflicts().size());
            return Outcome.CONFLICT;
        } catch (GitCommitApplier.LeaseLostException exception) {
            log.info("git_sync_lease_lost project={}", projectId);
            return Outcome.LOST;
        } catch (ApiException | ProcessEngineException exception) {
            String refused = commit;
            String message = describe(exception);
            finish(projectId, replica, row -> {
                recordError(row, ErrorKind.REFUSED, message);
                row.setConflicts(null);
                row.setFailedCommit(refused);
                row.setAttempts(0);
            });
            log.info("git_commit_refused project={} commit={}", projectId, refused);
            return Outcome.REFUSED;
        } catch (RuntimeException exception) {
            boolean remote = exception instanceof GitRemoteException;
            if (!remote) log.warn("git_sync_error project={}", projectId, exception);
            String message = remote ? exception.getMessage()
                    : "The commit could not be applied because of an internal error; it will be tried again";
            finish(projectId, replica, row -> {
                recordError(row, ErrorKind.UNREACHABLE, message);
                row.setAttempts(row.getAttempts() + 1);
            });
            return Outcome.UNREACHABLE;
        }
    }

    /** Sends what Studio changed, once the project holds {@code head}; {@code otherwise} when there is nothing to send. */
    private Outcome send(ProjectGitLinkEntity link, String replica, GitRemoteClient.Remote remote, String head,
            Outcome otherwise) {
        String projectId = link.getProjectId();
        GitStudioCommits.Outgoing outgoing = studio.outgoing(projectId, replica, link.isRetryFailed());
        if (outgoing == null) {
            // A push that failed stays visible until it succeeds or nothing is left to send.
            finish(projectId, replica, row -> {
                if (row.getLastErrorKind() != ErrorKind.PUSH || row.getEditedAt() == null) clearError(row);
            });
            return otherwise;
        }
        String commit;
        try {
            commit = remotes.push(remote, head, outgoing.writes(), outgoing.message(), outgoing.editors());
        } catch (GitRemoteException exception) {
            finish(projectId, replica, row -> {
                recordError(row, ErrorKind.PUSH, exception.getMessage());
                row.setFailedCommit(null);
                row.setAttempts(row.getAttempts() + 1);
            });
            log.info("git_push_refused project={}", projectId);
            return Outcome.UNREACHABLE;
        }
        studio.sent(projectId, replica, outgoing, commit);
        finish(projectId, replica, GitSyncWorker::clearError);
        log.info("git_commit_sent project={} commit={} files={}", projectId, commit, outgoing.writes().size());
        return Outcome.SENT;
    }

    /** Ends the check if this replica still holds it, and plans the next one. */
    private void finish(String projectId, String replica, Consumer<ProjectGitLinkEntity> result) {
        transactions.executeWithoutResult(status -> links.findForUpdate(projectId)
                .filter(row -> replica.equals(row.getLeaseOwner())).ifPresent(row -> {
                    Instant now = Instant.now();
                    result.accept(row);
                    row.setLastCheckedAt(now);
                    row.setLeaseOwner(null);
                    row.setLeaseExpiresAt(null);
                    if (!row.isCheckRequested()) {
                        // Every check is spaced by the project's interval; an unanswered one waits longer each time.
                        long seconds = row.getPollIntervalSeconds();
                        if (row.getAttempts() > 1) {
                            seconds = Math.max(seconds, Math.min(3600, seconds << Math.min(row.getAttempts() - 1, 6)));
                        }
                        Instant next = now.plusSeconds(seconds);
                        Instant due = row.getAttempts() == 0 && row.getFailedCommit() == null
                                ? properties.commitDue(row) : null;
                        row.setNextCheckAt(due != null && due.isBefore(next) ? due : next);
                        row.setRetryFailed(false);
                    } else {
                        row.setNextCheckAt(now); // a push or a person asked while this check was running
                    }
                    links.save(row);
                }));
    }

    private static void clearError(ProjectGitLinkEntity row) {
        row.setLastError(null);
        row.setLastErrorAt(null);
        row.setLastErrorKind(null);
        row.setConflicts(null);
        row.setFailedCommit(null);
        row.setAttempts(0);
    }

    private static void recordError(ProjectGitLinkEntity row, ErrorKind kind, String message) {
        row.setLastErrorKind(kind);
        row.setLastError(message.length() > MAX_ERROR ? message.substring(0, MAX_ERROR) + "…" : message);
        row.setLastErrorAt(Instant.now());
    }

    /** The refusal as the author of the commit needs it: which file, and each problem in it. */
    private static String describe(RuntimeException exception) {
        List<String> lines = new ArrayList<>();
        lines.add(exception.getMessage() == null ? "The commit was refused" : exception.getMessage());
        List<?> items = List.of();
        if (exception instanceof BpmnValidationException validation) {
            items = validation.getIssues();
        } else if (exception instanceof ApiException api) {
            if (api.details().get("issues") instanceof List<?> issues) items = issues;
            else if (api.details().get("conflicts") instanceof List<?> conflicts) items = conflicts;
        }
        int shown = 0;
        for (Object item : items) {
            String line = null;
            if (item instanceof BpmnValidationIssue issue) {
                if (issue.severity() != ValidationSeverity.ERROR) continue;
                line = issue.message();
            } else if (item instanceof Map<?, ?> map) {
                Object text = map.containsKey("reason") ? map.get("reason") : map.get("message");
                line = map.get("path") + ": " + text;
            }
            if (line == null) continue;
            if (shown++ == MAX_ISSUES) {
                lines.add("- …");
                break;
            }
            lines.add("- " + line);
        }
        return String.join("\n", lines);
    }
}
