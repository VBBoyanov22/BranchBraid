CREATE TABLE mcp_credentials (
    account_id bigint NOT NULL,
    github_repository_id bigint NOT NULL,
    branch text NOT NULL,
    commit_sha varchar(40) NOT NULL CHECK (commit_sha ~ '^[0-9a-f]{40}$'),
    token_digest varchar(64) NOT NULL UNIQUE CHECK (token_digest ~ '^[0-9a-f]{64}$'),
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (account_id, github_repository_id, branch),
    FOREIGN KEY (account_id, github_repository_id, branch)
        REFERENCES repository_connections (account_id, github_repository_id, branch) ON DELETE CASCADE
);
