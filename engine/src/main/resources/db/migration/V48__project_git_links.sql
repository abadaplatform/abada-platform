-- G3: a project may be linked to a branch of a Git repository. One row per linked project;
-- a project without a row is edited in Studio as before. secret_enc and webhook_secret_enc are
-- AES-GCM encrypted like tool credentials. Portable SQL (H2 and PostgreSQL). Additive.
--
-- next_check_at drives the polling; a webhook or a "sync now" only moves it to the present.
-- lease_* make the synchronisation cluster-safe: one replica claims a due row, reads the
-- repository outside any transaction, then applies the commit only while it still holds the lease.
CREATE TABLE project_git_links (
    project_id            VARCHAR(36)   PRIMARY KEY REFERENCES projects (id),
    webhook_id            VARCHAR(36)   NOT NULL,
    repository            VARCHAR(500)  NOT NULL,
    branch                VARCHAR(255)  NOT NULL,
    auth_type             VARCHAR(16)   NOT NULL,
    username              VARCHAR(255),
    secret_enc            TEXT,
    secret_hint           VARCHAR(64),
    ssh_host_key          TEXT,
    webhook_secret_enc    TEXT          NOT NULL,
    poll_interval_seconds INTEGER       NOT NULL,
    replace_existing      BOOLEAN       DEFAULT FALSE NOT NULL,
    linked_by             VARCHAR(255)  NOT NULL,
    created_at            TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at            TIMESTAMP WITH TIME ZONE NOT NULL,
    last_commit           VARCHAR(64),
    last_commit_message   VARCHAR(255),
    last_synced_at        TIMESTAMP WITH TIME ZONE,
    last_checked_at       TIMESTAMP WITH TIME ZONE,
    last_error            TEXT,
    last_error_at         TIMESTAMP WITH TIME ZONE,
    failed_commit         VARCHAR(64),
    attempts              INTEGER       DEFAULT 0 NOT NULL,
    next_check_at         TIMESTAMP WITH TIME ZONE NOT NULL,
    check_requested       BOOLEAN       DEFAULT FALSE NOT NULL,
    retry_failed          BOOLEAN       DEFAULT FALSE NOT NULL,
    lease_owner           VARCHAR(255),
    lease_expires_at      TIMESTAMP WITH TIME ZONE,
    CONSTRAINT uk_project_git_links_webhook UNIQUE (webhook_id),
    CONSTRAINT ck_project_git_links_auth CHECK (auth_type IN ('NONE', 'HTTPS_TOKEN', 'SSH_KEY'))
);
CREATE INDEX idx_project_git_links_due ON project_git_links (next_check_at);

-- In a Git-managed project an approved Insight proposal waits for the commit that carries it.
ALTER TABLE insight_proposals DROP CONSTRAINT ck_insight_proposals_status;
ALTER TABLE insight_proposals ADD CONSTRAINT ck_insight_proposals_status
    CHECK (status IN ('DRAFT', 'IN_REVIEW', 'APPROVED', 'ADOPTED', 'REJECTED', 'SUPERSEDED'));
