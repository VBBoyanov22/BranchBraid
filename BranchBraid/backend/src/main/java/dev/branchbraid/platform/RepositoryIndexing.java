package dev.branchbraid.platform;

import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class RepositoryIndexing {
    private static final String INTERRUPTED = "The run was interrupted. Start indexing again.";
    private final JdbcClient jdbc;
    private final AccountBilling billing;
    private final GitHubClient github;
    private final SnapshotWorker worker;
    private final ReentrantLock workerSlot = new ReentrantLock(true);
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
        0, 1, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), Thread.ofPlatform().name("indexing-", 0).factory());

    RepositoryIndexing(JdbcClient jdbc, AccountBilling billing, GitHubClient github, SnapshotWorker worker) {
        this.jdbc = jdbc;
        this.billing = billing;
        this.github = github;
        this.worker = worker;
    }

    Status status(String email, long repositoryId, String branch, GitHubClient.Access access) {
        var target = find(email, repositoryId, branch);
        if (target.privateRepository() && access == null) {
            return new Status("reauthorize", null, null, null);
        }
        verifyPrivateMetadata(email, target, access);
        return readStatus(target);
    }

    Status start(String email, long repositoryId, String branch, GitHubClient.Access access) {
        var target = find(email, repositoryId, branch);
        var token = target.privateRepository() ? access : null;
        if (target.privateRepository() && token == null) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "Reconnect GitHub to index this repository");
        }
        verifyPrivateMetadata(email, target, token);
        return startTarget(email, target, token, false);
    }

    Status indexBranch(String email, Target target, GitHubClient.Access token) {
        return startTarget(email, target, token, true);
    }

    private Status startTarget(String email, Target target, GitHubClient.Access token, boolean inline) {
        UUID ticket = UUID.randomUUID();
        int enqueued = scoped("""
                INSERT INTO repository_indexes
                    (account_id, github_repository_id, branch, commit_sha, attempt_id, state, desired_generation, pipeline, lease_until)
                SELECT account_id, github_repository_id, branch, commit_sha, :ticket, 'queued', desired_generation, :pipeline,
                       CASE WHEN private_repository THEN now() + interval '4 minutes' END
                FROM repository_connections
                WHERE account_id = :account AND github_repository_id = :repo AND branch = :branch
                  AND commit_sha = :commit AND private_repository = :privateRepo AND desired_generation = :generation
                FOR UPDATE
                ON CONFLICT (account_id, github_repository_id, branch) DO UPDATE
                SET commit_sha = EXCLUDED.commit_sha, attempt_id = EXCLUDED.attempt_id, state = 'queued',
                    started_at = now(), failure = NULL, desired_generation = EXCLUDED.desired_generation,
                    pipeline = EXCLUDED.pipeline, lease_until = EXCLUDED.lease_until
                WHERE repository_indexes.commit_sha <> EXCLUDED.commit_sha OR repository_indexes.state = 'failed'
                   OR repository_indexes.desired_generation <> EXCLUDED.desired_generation
                   OR repository_indexes.pipeline <> EXCLUDED.pipeline OR repository_indexes.lease_until <= now()
                """, target).param("ticket", ticket).param("privateRepo", target.privateRepository())
            .param("pipeline", SnapshotWorker.PIPELINE).update();
        if (inline) {
            withWorkerSlot(email, target, token);
        } else if (target.privateRepository() && enqueued > 0) {
            try {
                executor.execute(() -> withWorkerSlot(email, target, token));
            } catch (RejectedExecutionException full) {
                scoped("""
                        UPDATE repository_indexes SET state = 'failed', lease_until = NULL, failure = 'Private indexer is busy. Retry shortly.'
                        WHERE account_id = :account AND github_repository_id = :repo AND branch = :branch AND attempt_id = :ticket AND state = 'queued'
                        """, target).param("ticket", ticket).update();
            }
        }
        return readStatus(target);
    }

    private void withWorkerSlot(String email, Target target, GitHubClient.Access token) {
        try {
            workerSlot.lockInterruptibly();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return;
        }
        try {
            claimAndRun(email, target, token);
        } finally {
            workerSlot.unlock();
        }
    }

    private record Queued(String email, Target target) {}

    @Scheduled(fixedDelayString = "${branchbraid.indexing.poll-ms:1000}")
    void pollPublic() {
        if (!workerSlot.tryLock()) return;
        try {
            jdbc.sql("""
                    SELECT a.email, r.account_id, r.github_repository_id, r.branch, r.full_name, r.commit_sha, r.desired_generation
                    FROM repository_indexes i JOIN repository_connections r USING (account_id, github_repository_id, branch)
                    JOIN accounts a ON a.id = r.account_id
                    WHERE NOT r.private_repository AND a.email_verified_at IS NOT NULL AND i.pipeline IN (:pipeline, 'polyglot-v3', 'polyglot-v2')
                      AND i.commit_sha = r.commit_sha AND i.desired_generation = r.desired_generation
                      AND (i.state = 'queued' OR (i.state IN ('fetching','parsing') AND i.lease_until <= now()))
                    ORDER BY i.started_at, i.account_id, i.github_repository_id, i.branch LIMIT 1
                    """).param("pipeline", SnapshotWorker.PIPELINE).query((row, i) -> new Queued(row.getString("email"),
                        new Target(row.getLong("account_id"), row.getLong("github_repository_id"), row.getString("branch"),
                            row.getString("full_name"), row.getString("commit_sha"), false, row.getLong("desired_generation"))))
                .optional().ifPresent(job -> claimAndRun(job.email(), job.target(), null));
        } finally {
            workerSlot.unlock();
        }
    }

    private void claimAndRun(String email, Target target, GitHubClient.Access access) {
        UUID attempt = UUID.randomUUID();
        int claimed = scoped("""
                UPDATE repository_indexes i SET state = 'fetching', attempt_id = :attempt, pipeline = :pipeline,
                    lease_until = now() + interval '4 minutes', failure = NULL
                FROM repository_connections r
                WHERE (i.account_id,i.github_repository_id,i.branch) = (r.account_id,r.github_repository_id,r.branch)
                  AND i.account_id = :account AND i.github_repository_id = :repo AND i.branch = :branch
                  AND (i.pipeline = :pipeline OR (NOT r.private_repository AND i.pipeline IN ('polyglot-v3', 'polyglot-v2')))
                  AND i.commit_sha = :commit AND r.commit_sha = i.commit_sha
                  AND i.desired_generation = :generation AND r.desired_generation = i.desired_generation
                  AND r.private_repository = :privateRepo
                  AND (i.state = 'queued' OR (i.state IN ('fetching','parsing') AND i.lease_until <= now()))
                """, target).param("attempt", attempt).param("privateRepo", target.privateRepository())
            .param("pipeline", SnapshotWorker.PIPELINE).update();
        if (claimed == 1) run(email, target, attempt, access);
    }

    Target find(String email, long repositoryId, String branch) {
        var target = jdbc.sql("""
                SELECT r.account_id, r.github_repository_id, r.branch, r.full_name, r.commit_sha, r.private_repository, r.desired_generation
                FROM repository_connections r JOIN accounts a ON a.id = r.account_id
                WHERE a.email = :email AND a.email_verified_at IS NOT NULL
                  AND r.github_repository_id = :repo AND r.branch = :branch
                """)
            .param("email", email).param("repo", repositoryId).param("branch", branch)
            .query((row, i) -> new Target(row.getLong("account_id"), row.getLong("github_repository_id"),
                row.getString("branch"), row.getString("full_name"), row.getString("commit_sha"),
                row.getBoolean("private_repository"), row.getLong("desired_generation")))
            .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (target.privateRepository() && !billing.privateAccess(email)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return target;
    }

    Status readStatus(Target target) {
        return scoped("""
                SELECT COALESCE(i.state, 'idle') AS state, i.failure, i.lease_until <= now() AS expired, r.active_commit_sha, snapshot #>> '{counts,tracked_entries}' AS tracked,
                    snapshot #>> '{counts,indexed_files}' AS indexed,
                    snapshot #>> '{counts,parsed_files}' AS parsed,
                    ARRAY(SELECT jsonb_object_keys(snapshot -> 'languages') ORDER BY 1) AS languages,
                    snapshot #>> '{counts,symbols}' AS symbols,
                    snapshot #>> '{counts,resolved_imports}' AS imports
                FROM repository_connections r
                LEFT JOIN repository_indexes i ON i.account_id = r.account_id AND i.github_repository_id = r.github_repository_id
                    AND i.branch = r.branch AND i.desired_generation = r.desired_generation
                    AND i.commit_sha = r.commit_sha AND (i.pipeline = :pipeline OR
                        (NOT r.private_repository AND i.pipeline IN ('polyglot-v3','polyglot-v2')
                         AND i.state IN ('queued','fetching','parsing')))
                LEFT JOIN repository_published_snapshots s ON s.account_id = r.account_id
                    AND s.github_repository_id = r.github_repository_id AND s.branch = r.branch
                    AND s.commit_sha = r.active_commit_sha AND s.pipeline = r.active_pipeline
                    AND s.private_repository = r.private_repository
                WHERE r.account_id = :account AND r.github_repository_id = :repo AND r.branch = :branch
                  AND r.commit_sha = :commit AND r.desired_generation = :generation
                """, target).param("pipeline", SnapshotWorker.PIPELINE)
            .query((row, i) -> {
                String state = row.getString("state");
                if (row.getBoolean("expired")) {
                    return new Status(target.privateRepository() ? "failed" : "queued", target.commit(), null,
                        target.privateRepository() ? INTERRUPTED : null, row.getString("active_commit_sha"));
                }
                var counts = state.equals("ready") ? new Counts(row.getInt("tracked"), row.getInt("indexed"),
                    row.getInt("parsed"), row.getInt("symbols"), row.getInt("imports"),
                    List.of((String[]) row.getArray("languages").getArray())) : null;
                return new Status(state, target.commit(), counts, row.getString("failure"), row.getString("active_commit_sha"));
            }).optional().orElseGet(() -> new Status("idle", target.commit(), null, null));
    }

    String repositoryMap(String email, long repositoryId, String branch, String commit, String query,
                         int offset, String file, GitHubClient.Access access) {
        if (!commit.matches("[0-9a-f]{40}") || query.length() > 200 || offset < 0 || offset > 2_000
                || (file != null && (file.isEmpty() || file.length() > 4096))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var target = authorizedTarget(email, repositoryId, branch, access);

        String statement = file == null ? """
            CROSS JOIN LATERAL (
                SELECT jsonb_build_object('files', COALESCE(jsonb_agg(item), '[]'::jsonb))::text AS result
                FROM (
                    SELECT jsonb_build_object('path', f->>'path', 'language', f->>'language',
                        'symbolCount', jsonb_array_length(f->'symbols')) AS item
                    FROM jsonb_array_elements(i.snapshot->'files') f
                    WHERE strpos(lower(f->>'path'), lower(:query)) > 0 OR EXISTS (
                        SELECT 1 FROM jsonb_array_elements(f->'symbols') symbol
                        WHERE strpos(lower(symbol->>'qualified_name'), lower(:query)) > 0
                    )
                    ORDER BY f->>'path' OFFSET :offset LIMIT 41
                ) page
            ) payload
            """ : """
            CROSS JOIN LATERAL (
                SELECT jsonb_build_object(
                    'file', (SELECT jsonb_build_object(
                        'path', f->>'path', 'language', f->>'language', 'parseStatus', f->>'parse_status',
                        'symbols', (SELECT COALESCE(jsonb_agg(s), '[]'::jsonb)
                            FROM (SELECT s FROM jsonb_array_elements(f->'symbols') s LIMIT 81) symbols))
                        FROM jsonb_array_elements(i.snapshot->'files') f WHERE f->>'path' = :file),
                    'incoming', (SELECT COALESCE(jsonb_agg(e), '[]'::jsonb)
                        FROM (SELECT e FROM jsonb_array_elements(i.snapshot->'edges') e
                            WHERE e->>'target' = :file LIMIT 41) edges),
                    'outgoing', (SELECT COALESCE(jsonb_agg(e), '[]'::jsonb)
                        FROM (SELECT e FROM jsonb_array_elements(i.snapshot->'edges') e
                            WHERE e->>'source' = :file LIMIT 41) edges)
                )::text AS result
            ) payload
            """;
        var lookup = mapSnapshot("payload.result", statement, target, commit);
        if (file == null) lookup.param("query", query).param("offset", offset);
        else lookup.param("file", file);
        return lookup.query(String.class).optional()
            .orElseThrow(() -> missingSnapshot(target, commit));
    }

    RepositorySearch.Results search(String email, long repositoryId, String branch, String commit,
                                    String query, String language, RepositorySearch.Scope scope,
                                    int offset, GitHubClient.Access access) {
        if (!commit.matches("[0-9a-f]{40}") || query.length() > 200 || language.length() > 64
                || offset < 0 || offset > 2_000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var target = authorizedTarget(email, repositoryId, branch, access);
        return mapSnapshot("""
            (i.snapshot -> 'files')::text,
            (i.snapshot -> 'edges')::text,
            (i.snapshot -> 'unresolved_imports')::text
            """, "", target, commit)
            .query((row, number) -> RepositorySearch.search(row.getString(1), row.getString(2),
                row.getString(3), query, language, scope, offset))
            .optional().orElseThrow(() -> missingSnapshot(target, commit));
    }

    RepositoryImpact.Report impact(String email, long repositoryId, String branch, String commit,
                                    String file, GitHubClient.Access access) {
        if (!commit.matches("[0-9a-f]{40}") || (file != null && (file.isEmpty() || file.length() > 4096))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var target = authorizedTarget(email, repositoryId, branch, access);
        var lookup = mapSnapshot("""
            COALESCE(i.snapshot->'edges', '[]'::jsonb)::text,
            CASE WHEN :file = '' THEN true ELSE EXISTS (
                SELECT 1 FROM jsonb_array_elements(i.snapshot->'files') f WHERE f->>'path' = :file
            ) END
            """, "", target, commit).param("file", file == null ? "" : file);
        return lookup.query((row, number) -> {
            if (!row.getBoolean(2)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "File is outside this snapshot");
            }
            return RepositoryImpact.analyze(row.getString(1), file);
        }).optional().orElseThrow(() -> missingSnapshot(target, commit));
    }

    String publicSnapshotSources(String email, long repositoryId, String branch, String commit) {
        var target = find(email, repositoryId, branch);
        if (target.privateRepository()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cross-repository impact uses public snapshots");
        }
        verifyAccess(email, target, null);
        return mapSnapshot("jsonb_build_object('files', i.snapshot->'files', 'skipped', i.snapshot->'skipped')::text",
            "", target, commit)
            .query(String.class).optional().orElseThrow(() -> missingSnapshot(target, commit));
    }

    Target authorizedTarget(String email, long repositoryId, String branch, GitHubClient.Access access) {
        var target = find(email, repositoryId, branch);
        if (target.privateRepository() && access == null) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "Reconnect GitHub to view this map");
        }
        verifyAccess(email, target, target.privateRepository() ? access : null);
        return target;
    }

    private ResponseStatusException missingSnapshot(Target target, String commit) {
        return target.commit().equals(commit)
            ? new ResponseStatusException(HttpStatus.NOT_FOUND, "No ready map for this commit")
            : new ResponseStatusException(HttpStatus.CONFLICT, "The pinned snapshot is unavailable");
    }

    private JdbcClient.StatementSpec mapSnapshot(String columns, String joins, Target target, String commit) {
        return scoped("SELECT " + columns + "\n" + """
                FROM repository_connections r
                JOIN LATERAL (
                    SELECT s.snapshot FROM repository_published_snapshots s
                    WHERE s.account_id = r.account_id AND s.github_repository_id = r.github_repository_id AND s.branch = r.branch
                      AND s.commit_sha = :pin AND s.private_repository = r.private_repository
                      AND s.pipeline IN (:pipeline, 'polyglot-v3', 'polyglot-v2')
                    ORDER BY (s.commit_sha = r.active_commit_sha AND s.pipeline = r.active_pipeline) DESC,
                        (s.pipeline = :pipeline) DESC, s.published_at DESC, s.pipeline DESC LIMIT 1
                ) i ON true
                """ + joins + """
                WHERE r.account_id = :account AND r.github_repository_id = :repo AND r.branch = :branch
                  AND r.private_repository = :privateRepo AND r.full_name = :fullName
                """, target).param("pin", commit).param("privateRepo", target.privateRepository()).param("fullName", target.fullName())
            .param("pipeline", SnapshotWorker.PIPELINE);
    }

    private String previousPublicSnapshot(Target target) {
        if (target.privateRepository()) return null;
        return scoped("""
                SELECT s.snapshot::text FROM repository_connections r
                JOIN repository_published_snapshots s
                  ON (s.account_id, s.github_repository_id, s.branch, s.commit_sha, s.pipeline)
                   = (r.account_id, r.github_repository_id, r.branch, r.active_commit_sha, r.active_pipeline)
                WHERE r.account_id = :account AND r.github_repository_id = :repo AND r.branch = :branch
                  AND r.commit_sha = :commit AND r.desired_generation = :generation AND r.full_name = :name
                  AND NOT r.private_repository AND NOT s.private_repository AND s.pipeline = :pipeline
                  AND s.snapshot->'parser_profile' IS NOT NULL
                """, target).param("name", target.fullName()).param("pipeline", SnapshotWorker.PIPELINE)
            .query(String.class).optional().orElse(null);
    }

    private void run(String email, Target target, UUID attempt, GitHubClient.Access access) {
        try {
            verifyAccess(email, target, access);
            String artifact = worker.build(target.fullName(), target.commit(), access, !target.privateRepository(),
                () -> update(target, attempt, "parsing", null) == 1, () -> previousPublicSnapshot(target));
            verifyAccess(email, target, access);
            publish(target, attempt, artifact);
        } catch (ResponseStatusException denied) {
            fail(target, attempt, "GitHub access changed or could not be verified. Check the connection and try again.");
        } catch (SnapshotWorker.IndexingFailure failure) {
            fail(target, attempt, failure.getMessage());
        } catch (RuntimeException failure) {
            fail(target, attempt, "The index could not be saved. Try again.");
        }
    }

    void verifyPrivateMetadata(String email, Target target, GitHubClient.Access access) {
        if (target.privateRepository()) verifyAccess(email, target, access);
    }

    private void verifyAccess(String email, Target target, GitHubClient.Access access) {
        if (target.privateRepository() && (access == null || !access.expiresAt().isAfter(Instant.now())
                || !billing.privateAccess(email))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        var repo = github.repository(access, target.repositoryId(), target.fullName());
        if (repo.nonPublic() != target.privateRepository()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    private void fail(Target target, UUID attempt, String message) {
        if (!target.privateRepository() && Thread.currentThread().isInterrupted()) {
            update(target, attempt, "queued", null);
        } else {
            update(target, attempt, "failed", message);
        }
    }

    private int update(Target target, UUID attempt, String state, String failure) {
        return scoped("""
                UPDATE repository_indexes i SET state = :state, failure = :failure,
                    lease_until = CASE WHEN :state = 'parsing' THEN now() + interval '4 minutes' END
                WHERE i.account_id = :account AND i.github_repository_id = :repo AND i.branch = :branch
                  AND i.commit_sha = :commit AND i.desired_generation = :generation AND i.attempt_id = :attempt AND i.lease_until > now() AND i.state IN ('fetching', 'parsing')
                  AND EXISTS (SELECT 1 FROM repository_connections r WHERE r.account_id = i.account_id
                      AND r.github_repository_id = i.github_repository_id AND r.branch = i.branch
                      AND r.commit_sha = i.commit_sha AND r.desired_generation = i.desired_generation AND r.private_repository = :privateRepo)
                """, target)
            .param("attempt", attempt).param("state", state)
            .param("privateRepo", target.privateRepository()).param("failure", failure).update();
    }

    private void publish(Target target, UUID attempt, String artifact) {
        // Lock the binding first, as claim does. Publication and the active pointer move in one statement.
        scoped("""
                WITH binding AS MATERIALIZED (
                    SELECT account_id, github_repository_id, branch FROM repository_connections
                    WHERE account_id = :account AND github_repository_id = :repo AND branch = :branch
                      AND commit_sha = :commit AND desired_generation = :generation AND private_repository = :privateRepo
                    FOR UPDATE
                ), finished AS (
                    UPDATE repository_indexes i SET state = 'ready', failure = NULL, lease_until = NULL
                    FROM binding b WHERE (i.account_id, i.github_repository_id, i.branch) = (b.account_id, b.github_repository_id, b.branch)
                      AND i.attempt_id = :attempt AND i.commit_sha = :commit AND i.desired_generation = :generation
                      AND i.pipeline = :pipeline AND i.state = 'parsing' AND i.lease_until > now()
                    RETURNING i.account_id, i.github_repository_id, i.branch
                ), stored AS (
                    INSERT INTO repository_published_snapshots
                        (account_id, github_repository_id, branch, commit_sha, pipeline, private_repository, snapshot)
                    SELECT account_id, github_repository_id, branch, :commit, :pipeline, :privateRepo, CAST(:artifact AS jsonb)
                    FROM finished ON CONFLICT DO NOTHING
                )
                UPDATE repository_connections r SET active_commit_sha = :commit, active_pipeline = :pipeline
                FROM finished f WHERE (r.account_id, r.github_repository_id, r.branch) = (f.account_id, f.github_repository_id, f.branch)
                """, target).param("privateRepo", target.privateRepository()).param("attempt", attempt)
            .param("pipeline", SnapshotWorker.PIPELINE).param("artifact", artifact).update();
    }

    private JdbcClient.StatementSpec scoped(String sql, Target target) {
        return jdbc.sql(sql).param("account", target.accountId()).param("repo", target.repositoryId())
            .param("branch", target.branch()).param("commit", target.commit()).param("generation", target.generation());
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }

    record Status(String state, String commit, Counts counts, String failure, String activeCommit) {
        Status(String state, String commit, Counts counts, String failure) { this(state, commit, counts, failure, null); }
    }
    record Counts(int trackedFiles, int indexedFiles, int parsedFiles, int symbols, int imports,
                  List<String> languages) {}
    record Target(long accountId, long repositoryId, String branch, String fullName,
                          String commit, boolean privateRepository, long generation) {
        Target(long accountId, long repositoryId, String branch, String fullName, String commit, boolean privateRepository) {
            this(accountId, repositoryId, branch, fullName, commit, privateRepository, 1);
        }
    }
}
