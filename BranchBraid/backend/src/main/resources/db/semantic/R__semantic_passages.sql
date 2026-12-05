-- Opt-in Flyway location. An administrator installs the public.vector extension first.
CREATE TABLE IF NOT EXISTS semantic_passages (
    profile_id bigint NOT NULL REFERENCES semantic_snapshot_profiles ON DELETE CASCADE,
    ordinal integer NOT NULL,
    path text NOT NULL,
    start_line integer NOT NULL,
    end_line integer NOT NULL,
    excerpt text NOT NULL,
    embedding public.vector NOT NULL,
    PRIMARY KEY (profile_id, ordinal)
);
