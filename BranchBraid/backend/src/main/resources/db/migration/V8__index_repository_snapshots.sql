CREATE TABLE repository_indexes (
    account_id bigint NOT NULL,
    github_repository_id bigint NOT NULL,
    branch text NOT NULL,
    commit_sha varchar(40) NOT NULL CHECK (commit_sha ~ '^[0-9a-f]{40}$'),
    attempt_id uuid NOT NULL,
    state text NOT NULL CHECK (state IN ('fetching', 'parsing', 'ready', 'failed')),
    started_at timestamptz NOT NULL DEFAULT now(),
    failure text,
    snapshot jsonb,
    PRIMARY KEY (account_id, github_repository_id, branch),
    FOREIGN KEY (account_id, github_repository_id, branch)
        REFERENCES repository_connections (account_id, github_repository_id, branch) ON DELETE CASCADE
);
