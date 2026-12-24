package com.abada.engine.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * The Git branch a project follows (G3, V48; G4, V49). Its presence is what
 * makes the project Git-managed; its mode says whether Studio is read-only or
 * sends its changes to the branch. Every writer locks the row first, so it
 * carries no optimistic version.
 */
@Entity
@Table(name = "project_git_links")
public class ProjectGitLinkEntity {
    public enum AuthType { NONE, HTTPS_TOKEN, SSH_KEY }

    /** READ_ONLY: only commits change the project (G3). TWO_WAY: changes made in Studio become commits too (G4). */
    public enum Mode { READ_ONLY, TWO_WAY }

    /** What the last error stopped: reading the server, applying a commit, sending one, or a file changed twice. */
    public enum ErrorKind { UNREACHABLE, REFUSED, PUSH, CONFLICT }

    @Id
    @Column(name = "project_id", nullable = false)
    private String projectId;
    @Column(name = "webhook_id", nullable = false)
    private String webhookId;
    @Column(name = "repository", nullable = false)
    private String repository;
    @Column(name = "branch", nullable = false)
    private String branch;
    @Enumerated(EnumType.STRING)
    @Column(name = "auth_type", nullable = false)
    private AuthType authType;
    @Column(name = "username")
    private String username;
    @Column(name = "secret_enc", columnDefinition = "TEXT")
    private String secretEnc;
    @Column(name = "secret_hint")
    private String secretHint;
    @Column(name = "ssh_host_key", columnDefinition = "TEXT")
    private String sshHostKey;
    @Column(name = "webhook_secret_enc", nullable = false, columnDefinition = "TEXT")
    private String webhookSecretEnc;
    @Column(name = "poll_interval_seconds", nullable = false)
    private int pollIntervalSeconds;
    @Column(name = "replace_existing", nullable = false)
    private boolean replaceExisting;
    @Column(name = "linked_by", nullable = false)
    private String linkedBy;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    @Column(name = "last_commit")
    private String lastCommit;
    @Column(name = "last_commit_message")
    private String lastCommitMessage;
    @Column(name = "last_synced_at")
    private Instant lastSyncedAt;
    @Column(name = "last_checked_at")
    private Instant lastCheckedAt;
    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;
    @Column(name = "last_error_at")
    private Instant lastErrorAt;
    @Column(name = "failed_commit")
    private String failedCommit;
    @Column(name = "attempts", nullable = false)
    private int attempts;
    @Column(name = "next_check_at", nullable = false)
    private Instant nextCheckAt;
    @Column(name = "check_requested", nullable = false)
    private boolean checkRequested;
    @Column(name = "retry_failed", nullable = false)
    private boolean retryFailed;
    @Column(name = "lease_owner")
    private String leaseOwner;
    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;
    @Enumerated(EnumType.STRING)
    @Column(name = "sync_mode", nullable = false)
    private Mode mode = Mode.READ_ONLY;
    @Column(name = "sync_state", columnDefinition = "TEXT")
    private String syncState;
    @Column(name = "conflicts", columnDefinition = "TEXT")
    private String conflicts;
    @Enumerated(EnumType.STRING)
    @Column(name = "last_error_kind")
    private ErrorKind lastErrorKind;
    @Column(name = "first_edited_at")
    private Instant firstEditedAt;
    @Column(name = "edited_at")
    private Instant editedAt;
    @Column(name = "edited_by", columnDefinition = "TEXT")
    private String editedBy;

    public String getProjectId() { return projectId; }
    public void setProjectId(String value) { projectId = value; }
    public String getWebhookId() { return webhookId; }
    public void setWebhookId(String value) { webhookId = value; }
    public String getRepository() { return repository; }
    public void setRepository(String value) { repository = value; }
    public String getBranch() { return branch; }
    public void setBranch(String value) { branch = value; }
    public AuthType getAuthType() { return authType; }
    public void setAuthType(AuthType value) { authType = value; }
    public String getUsername() { return username; }
    public void setUsername(String value) { username = value; }
    public String getSecretEnc() { return secretEnc; }
    public void setSecretEnc(String value) { secretEnc = value; }
    public String getSecretHint() { return secretHint; }
    public void setSecretHint(String value) { secretHint = value; }
    public String getSshHostKey() { return sshHostKey; }
    public void setSshHostKey(String value) { sshHostKey = value; }
    public String getWebhookSecretEnc() { return webhookSecretEnc; }
    public void setWebhookSecretEnc(String value) { webhookSecretEnc = value; }
    public int getPollIntervalSeconds() { return pollIntervalSeconds; }
    public void setPollIntervalSeconds(int value) { pollIntervalSeconds = value; }
    public boolean isReplaceExisting() { return replaceExisting; }
    public void setReplaceExisting(boolean value) { replaceExisting = value; }
    public String getLinkedBy() { return linkedBy; }
    public void setLinkedBy(String value) { linkedBy = value; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant value) { createdAt = value; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant value) { updatedAt = value; }
    public String getLastCommit() { return lastCommit; }
    public void setLastCommit(String value) { lastCommit = value; }
    public String getLastCommitMessage() { return lastCommitMessage; }
    public void setLastCommitMessage(String value) { lastCommitMessage = value; }
    public Instant getLastSyncedAt() { return lastSyncedAt; }
    public void setLastSyncedAt(Instant value) { lastSyncedAt = value; }
    public Instant getLastCheckedAt() { return lastCheckedAt; }
    public void setLastCheckedAt(Instant value) { lastCheckedAt = value; }
    public String getLastError() { return lastError; }
    public void setLastError(String value) { lastError = value; }
    public Instant getLastErrorAt() { return lastErrorAt; }
    public void setLastErrorAt(Instant value) { lastErrorAt = value; }
    public String getFailedCommit() { return failedCommit; }
    public void setFailedCommit(String value) { failedCommit = value; }
    public int getAttempts() { return attempts; }
    public void setAttempts(int value) { attempts = value; }
    public Instant getNextCheckAt() { return nextCheckAt; }
    public void setNextCheckAt(Instant value) { nextCheckAt = value; }
    public boolean isCheckRequested() { return checkRequested; }
    public void setCheckRequested(boolean value) { checkRequested = value; }
    public boolean isRetryFailed() { return retryFailed; }
    public void setRetryFailed(boolean value) { retryFailed = value; }
    public String getLeaseOwner() { return leaseOwner; }
    public void setLeaseOwner(String value) { leaseOwner = value; }
    public Instant getLeaseExpiresAt() { return leaseExpiresAt; }
    public void setLeaseExpiresAt(Instant value) { leaseExpiresAt = value; }
    public Mode getMode() { return mode; }
    public void setMode(Mode value) { mode = value; }
    public String getSyncState() { return syncState; }
    public void setSyncState(String value) { syncState = value; }
    public String getConflicts() { return conflicts; }
    public void setConflicts(String value) { conflicts = value; }
    public ErrorKind getLastErrorKind() { return lastErrorKind; }
    public void setLastErrorKind(ErrorKind value) { lastErrorKind = value; }
    public Instant getFirstEditedAt() { return firstEditedAt; }
    public void setFirstEditedAt(Instant value) { firstEditedAt = value; }
    public Instant getEditedAt() { return editedAt; }
    public void setEditedAt(Instant value) { editedAt = value; }
    public String getEditedBy() { return editedBy; }
    public void setEditedBy(String value) { editedBy = value; }
}
