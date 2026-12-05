ALTER TABLE repository_indexes DROP CONSTRAINT repository_indexes_state_check;
ALTER TABLE repository_indexes ADD CONSTRAINT repository_indexes_state_check
    CHECK (state IN ('queued', 'fetching', 'parsing', 'ready', 'failed'));
ALTER TABLE repository_indexes ADD COLUMN lease_until timestamptz;
UPDATE repository_indexes SET lease_until = started_at + interval '4 minutes'
WHERE state IN ('fetching', 'parsing');
CREATE INDEX repository_indexes_pending ON repository_indexes (started_at, account_id, github_repository_id, branch)
WHERE state IN ('queued', 'fetching', 'parsing');
