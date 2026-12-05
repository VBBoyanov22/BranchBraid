CREATE TABLE project_setup_sessions (
    project_id uuid PRIMARY KEY REFERENCES projects(id) ON DELETE CASCADE,
    token_hash char(64) NOT NULL UNIQUE,
    expires_at timestamptz NOT NULL,
    repository_url varchar(165),
    branch varchar(255),
    head varchar(40) CHECK (head ~ '^[0-9a-f]{40}$'),
    approved_at timestamptz,
    CHECK ((head IS NULL) = (repository_url IS NULL) AND (head IS NULL) = (branch IS NULL)),
    CHECK (approved_at IS NULL OR head IS NOT NULL)
);
