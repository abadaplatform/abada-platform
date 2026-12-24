-- G4: a linked project may also send what is changed in Studio to its branch. READ_ONLY is the G3 behaviour.
--
-- sync_state remembers, for each file, what the branch and the project held after the last synchronization, so
-- the next one can tell which side changed it without reading any history. conflicts lists the files changed on
-- both sides, until a person chooses. edited_* group the changes of Studio into one commit.
-- Portable SQL (H2 and PostgreSQL). Additive.
ALTER TABLE project_git_links ADD COLUMN sync_mode VARCHAR(16) DEFAULT 'READ_ONLY' NOT NULL;
ALTER TABLE project_git_links ADD COLUMN sync_state TEXT;
ALTER TABLE project_git_links ADD COLUMN conflicts TEXT;
ALTER TABLE project_git_links ADD COLUMN last_error_kind VARCHAR(16);
ALTER TABLE project_git_links ADD COLUMN first_edited_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE project_git_links ADD COLUMN edited_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE project_git_links ADD COLUMN edited_by TEXT;
ALTER TABLE project_git_links ADD CONSTRAINT ck_project_git_links_mode CHECK (sync_mode IN ('READ_ONLY', 'TWO_WAY'));
