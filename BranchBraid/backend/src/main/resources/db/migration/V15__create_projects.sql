CREATE TABLE projects (
    id uuid PRIMARY KEY,
    account_id bigint NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    name varchar(100) NOT NULL CHECK (length(trim(name)) > 0),
    request_key uuid,
    created_at timestamptz NOT NULL DEFAULT now(),
    github_repository_id bigint,
    branch text,
    UNIQUE (account_id, request_key),
    CHECK ((github_repository_id IS NULL) = (branch IS NULL)),
    FOREIGN KEY (account_id, github_repository_id, branch)
        REFERENCES repository_connections(account_id, github_repository_id, branch)
        ON DELETE SET NULL (github_repository_id, branch)
);
CREATE INDEX projects_connection_idx ON projects(account_id, github_repository_id, branch)
    WHERE github_repository_id IS NOT NULL;
