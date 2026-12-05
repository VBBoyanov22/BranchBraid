CREATE TABLE repository_connections (
    account_id bigint NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    github_repository_id bigint NOT NULL,
    full_name text NOT NULL,
    branch text NOT NULL,
    commit_sha varchar(40) NOT NULL CHECK (commit_sha ~ '^[0-9a-f]{40}$'),
    private_repository boolean NOT NULL,
    connected_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, github_repository_id, branch)
);
