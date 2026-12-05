CREATE TABLE mcp_agent_pairings (
    account_id bigint NOT NULL,
    github_repository_id bigint NOT NULL,
    branch text NOT NULL,
    commit_sha varchar(40) NOT NULL CHECK (commit_sha ~ '^[0-9a-f]{40}$'),
    id uuid NOT NULL UNIQUE,
    code_challenge varchar(43) CHECK (code_challenge ~ '^[A-Za-z0-9_-]{43}$'),
    approved boolean NOT NULL DEFAULT false CHECK (NOT approved OR code_challenge IS NOT NULL),
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (account_id, github_repository_id, branch),
    FOREIGN KEY (account_id, github_repository_id, branch)
        REFERENCES repository_connections (account_id, github_repository_id, branch) ON DELETE CASCADE
);
