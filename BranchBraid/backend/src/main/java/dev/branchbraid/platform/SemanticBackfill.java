package dev.branchbraid.platform;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@ConditionalOnProperty(name = "branchbraid.semantic.enabled", havingValue = "true")
class SemanticBackfill {
    private static final Logger LOG = LoggerFactory.getLogger(SemanticBackfill.class);
    private final JdbcClient jdbc;
    private final LocalEmbeddingEncoder encoder;
    private final SemanticRetrieval retrieval;

    SemanticBackfill(JdbcClient jdbc, LocalEmbeddingEncoder encoder, SemanticRetrieval retrieval) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.retrieval = retrieval;
    }

    record Job(String email, long repositoryId, String branch, String commit, String pipeline, String model, UUID claim) {}

    @Scheduled(fixedDelayString = "${branchbraid.semantic.poll-ms:5000}")
    void indexNext() {
        String model;
        try {
            model = encoder.profileId();
        } catch (ResponseStatusException failure) {
            if (failure.getStatusCode().value() != 429) LOG.warn("Semantic encoder unavailable (HTTP {})", failure.getStatusCode().value());
            return;
        }
        UUID claim = UUID.randomUUID();
        var job = jdbc.sql("""
            WITH candidate AS (
                SELECT s.account_id, s.github_repository_id, s.branch, s.commit_sha, s.pipeline
                FROM repository_connections r
                JOIN accounts a ON a.id=r.account_id AND a.email_verified_at IS NOT NULL
                JOIN repository_published_snapshots s ON
                    (s.account_id,s.github_repository_id,s.branch,s.commit_sha,s.pipeline,s.private_repository) =
                    (r.account_id,r.github_repository_id,r.branch,r.active_commit_sha,r.active_pipeline,r.private_repository)
                LEFT JOIN semantic_snapshot_profiles p ON
                    (p.account_id,p.github_repository_id,p.branch,p.commit_sha,p.pipeline,p.model_profile) =
                    (s.account_id,s.github_repository_id,s.branch,s.commit_sha,s.pipeline,:model)
                LEFT JOIN semantic_backfill_attempts t ON
                    (t.account_id,t.github_repository_id,t.branch,t.commit_sha,t.pipeline,t.model_profile) =
                    (s.account_id,s.github_repository_id,s.branch,s.commit_sha,s.pipeline,:model)
                WHERE NOT r.private_repository AND p.id IS NULL AND s.pipeline IN (:current, 'polyglot-v3', 'polyglot-v2')
                    AND (t.retry_after IS NULL OR t.retry_after <= now())
                    AND jsonb_path_exists(s.snapshot, '$.files[*].source_excerpt ? (@ != "")')
                ORDER BY s.published_at, s.account_id, s.github_repository_id, s.branch
                LIMIT 1 FOR UPDATE OF r SKIP LOCKED
            ), claimed AS (
                INSERT INTO semantic_backfill_attempts(account_id,github_repository_id,branch,commit_sha,pipeline,
                    model_profile,claim_id,retry_after)
                SELECT account_id,github_repository_id,branch,commit_sha,pipeline,:model,:claim,now()+interval '5 minutes'
                FROM candidate
                ON CONFLICT (account_id,github_repository_id,branch,commit_sha,pipeline,model_profile)
                DO UPDATE SET claim_id=excluded.claim_id,retry_after=excluded.retry_after
                    WHERE semantic_backfill_attempts.retry_after <= now()
                RETURNING account_id,github_repository_id,branch,commit_sha,pipeline,model_profile,claim_id
            )
            SELECT a.email,c.github_repository_id,c.branch,c.commit_sha,c.pipeline,c.model_profile,c.claim_id
            FROM claimed c JOIN accounts a ON a.id=c.account_id
            """).param("model", SemanticRetrieval.storageProfile(model)).param("claim", claim).param("current", SnapshotWorker.PIPELINE)
            .query((row, i) -> new Job(row.getString(1), row.getLong(2), row.getString(3), row.getString(4),
                row.getString(5), model, row.getObject(7, UUID.class))).optional();
        if (job.isEmpty()) return;
        var target = job.get();
        try {
            retrieval.buildClaim(target);
        } catch (ResponseStatusException failure) {
            LOG.info("Semantic indexing deferred for claim {} (HTTP {})", claim, failure.getStatusCode().value());
        }
    }
}
