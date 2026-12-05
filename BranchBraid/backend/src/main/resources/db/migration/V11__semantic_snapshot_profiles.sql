CREATE TABLE semantic_snapshot_profiles (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id bigint NOT NULL,
    github_repository_id bigint NOT NULL,
    branch text NOT NULL,
    commit_sha varchar(40) NOT NULL,
    pipeline text NOT NULL,
    private_repository boolean NOT NULL DEFAULT false CHECK (NOT private_repository),
    model_profile text NOT NULL,
    dimensions integer NOT NULL CHECK (dimensions BETWEEN 1 AND 1536),
    passages integer NOT NULL CHECK (passages BETWEEN 1 AND 256),
    partial boolean NOT NULL,
    FOREIGN KEY (account_id, github_repository_id, branch, commit_sha, pipeline, private_repository)
        REFERENCES repository_published_snapshots (account_id, github_repository_id, branch, commit_sha, pipeline, private_repository)
        ON DELETE CASCADE,
    UNIQUE (account_id, github_repository_id, branch, commit_sha, pipeline, model_profile)
);
