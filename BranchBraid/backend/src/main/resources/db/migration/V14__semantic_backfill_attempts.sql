CREATE TABLE semantic_backfill_attempts (
    account_id bigint NOT NULL,
    github_repository_id bigint NOT NULL,
    branch text NOT NULL,
    commit_sha varchar(40) NOT NULL,
    pipeline text NOT NULL,
    private_repository boolean NOT NULL DEFAULT false CHECK (NOT private_repository),
    model_profile text NOT NULL,
    claim_id uuid NOT NULL,
    retry_after timestamptz NOT NULL,
    PRIMARY KEY (account_id, github_repository_id, branch, commit_sha, pipeline, model_profile),
    FOREIGN KEY (account_id, github_repository_id, branch, commit_sha, pipeline, private_repository)
        REFERENCES repository_published_snapshots ON DELETE CASCADE
);
