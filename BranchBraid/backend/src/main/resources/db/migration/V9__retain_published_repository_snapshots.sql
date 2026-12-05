CREATE SEQUENCE repository_observation_seq;
ALTER TABLE repository_connections
    ADD COLUMN observation_id bigint NOT NULL DEFAULT nextval('repository_observation_seq'),
    ADD COLUMN desired_generation bigint NOT NULL DEFAULT 1,
    ADD COLUMN active_commit_sha varchar(40),
    ADD COLUMN active_pipeline text;

CREATE TABLE repository_published_snapshots (
    account_id bigint NOT NULL,
    github_repository_id bigint NOT NULL,
    branch text NOT NULL,
    commit_sha varchar(40) NOT NULL CHECK (commit_sha ~ '^[0-9a-f]{40}$'),
    pipeline text NOT NULL,
    private_repository boolean NOT NULL,
    snapshot jsonb NOT NULL,
    published_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, github_repository_id, branch, commit_sha, pipeline, private_repository),
    FOREIGN KEY (account_id, github_repository_id, branch)
        REFERENCES repository_connections (account_id, github_repository_id, branch) ON DELETE CASCADE
);

-- V8 recorded visibility on the binding only. A retired SHA with unknown visibility
-- must not become readable through a public binding during the upgrade.
INSERT INTO repository_published_snapshots
    (account_id, github_repository_id, branch, commit_sha, pipeline, private_repository, snapshot)
SELECT i.account_id, i.github_repository_id, i.branch, i.commit_sha, i.snapshot->>'pipeline',
       r.private_repository OR r.commit_sha <> i.commit_sha, i.snapshot
FROM repository_indexes i JOIN repository_connections r USING (account_id, github_repository_id, branch)
WHERE i.state = 'ready' AND i.snapshot->>'pipeline' IS NOT NULL;

UPDATE repository_connections r SET active_commit_sha = s.commit_sha, active_pipeline = s.pipeline
FROM repository_published_snapshots s
WHERE (r.account_id, r.github_repository_id, r.branch, r.private_repository) =
      (s.account_id, s.github_repository_id, s.branch, s.private_repository);

ALTER TABLE repository_connections ADD CONSTRAINT active_snapshot_binding
    FOREIGN KEY (account_id, github_repository_id, branch, active_commit_sha, active_pipeline, private_repository)
    REFERENCES repository_published_snapshots (account_id, github_repository_id, branch, commit_sha, pipeline, private_repository)
    DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE repository_indexes ADD COLUMN desired_generation bigint NOT NULL DEFAULT 1, ADD COLUMN pipeline text;
UPDATE repository_indexes SET pipeline = COALESCE(snapshot->>'pipeline','polyglot-v2');
ALTER TABLE repository_indexes ALTER COLUMN pipeline SET NOT NULL, DROP COLUMN snapshot;
