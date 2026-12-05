package dev.branchbraid.platform;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@Service
@ConditionalOnProperty(name = "branchbraid.semantic.enabled", havingValue = "true")
class SemanticRetrieval {
    private static final String BINDING = """
        FROM repository_published_snapshots s JOIN repository_connections r USING (account_id, github_repository_id, branch)
        JOIN accounts a ON a.id = r.account_id
        WHERE a.email = :email AND a.email_verified_at IS NOT NULL AND r.github_repository_id = :repo AND r.branch = :branch
          AND s.pipeline IN (:currentPipeline,'polyglot-v3','polyglot-v2')
          AND s.commit_sha = :commit AND r.full_name = :name AND NOT s.private_repository AND NOT r.private_repository
        """;
    private static final String PREFERRED = """
         ORDER BY (s.commit_sha = r.active_commit_sha AND s.pipeline = r.active_pipeline) DESC,
                  (s.pipeline = :currentPipeline) DESC, s.published_at DESC, s.pipeline DESC LIMIT 1
        """;
    private static final String ACTIVE_CLAIM = """
         AND s.pipeline = :claimedPipeline AND r.active_commit_sha = s.commit_sha AND r.active_pipeline = s.pipeline
        """;
    private final RepositoryIndexing indexing;
    private final GitHubClient github;
    private final LocalEmbeddingEncoder encoder;
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    SemanticRetrieval(RepositoryIndexing indexing, GitHubClient github, LocalEmbeddingEncoder encoder,
            JdbcClient jdbc, TransactionTemplate transactions, ObjectMapper json) {
        this.indexing = indexing;
        this.github = github;
        this.encoder = encoder;
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json;
        jdbc.sql("SELECT embedding FROM semantic_passages WHERE false").query((row, i) -> 0).list();
    }

    record Scope(String email, long repo, String branch, String commit, String name) {}
    record Passage(String path, int startLine, int endLine, String excerpt) {}
    record Coverage(String commit, String pipeline, String modelProfile, int passages, boolean partial) {}
    record Hit(String path, int startLine, int endLine, String excerpt, double cosine) {}
    record Results(Coverage coverage, List<Hit> hits) {}
    record FileExcerpt(String path, String excerpt, boolean truncated) {}
    private record Snapshot(String pipeline, String files) {}
    private record Profile(long id, int dimensions, Coverage coverage) {}

    private Scope authorize(String email, long repo, String branch, String commit) {
        if (!commit.matches("[0-9a-f]{40}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var target = indexing.find(email, repo, branch);
        if (target.privateRepository() || github.repository(null, repo, target.fullName()).nonPublic()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Semantic indexing is available for public repositories");
        }
        return new Scope(email, repo, branch, commit, target.fullName());
    }

    private JdbcClient.StatementSpec scoped(String sql, Scope scope) {
        return jdbc.sql(sql).param("email", scope.email()).param("repo", scope.repo()).param("branch", scope.branch())
            .param("commit", scope.commit()).param("name", scope.name()).param("currentPipeline", SnapshotWorker.PIPELINE);
    }

    Coverage build(String email, long repo, String branch, String commit) {
        return build(authorize(email, repo, branch, commit), null);
    }

    Coverage buildClaim(SemanticBackfill.Job job) {
        return build(authorize(job.email(), job.repositoryId(), job.branch(), job.commit()), job);
    }

    private Coverage build(Scope scope, SemanticBackfill.Job job) {
        String selection = job == null ? PREFERRED : ACTIVE_CLAIM;
        var query = scoped("""
            SELECT s.pipeline, (SELECT jsonb_agg(jsonb_build_object('path', f->>'path', 'excerpt', f->>'source_excerpt',
                    'truncated', COALESCE(f->'source_excerpt_truncated', 'false'::jsonb)) ORDER BY f->>'path')::text
                FROM jsonb_array_elements(s.snapshot->'files') f) AS files
            """ + BINDING + selection, scope);
        if (job != null) query.param("claimedPipeline", job.pipeline());
        var snapshot = query.query((row, i) -> new Snapshot(row.getString("pipeline"), row.getString("files"))).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Publish the snapshot first"));
        var collected = collectPassages(snapshot.files() == null ? new FileExcerpt[0]
            : json.readValue(snapshot.files(), FileExcerpt[].class));
        var passages = collected.passages();
        boolean partial = collected.partial();
        if (passages.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "Reindex a public snapshot with source excerpts");
        var output = encoder.encode("passage", passages.stream().map(Passage::excerpt).toList());
        if (job != null && !job.model().equals(output.profile())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The claimed embedding profile changed");
        }
        var coverage = new Coverage(scope.commit(), snapshot.pipeline(), output.profile(), passages.size(), partial || output.truncated());
        authorize(scope.email(), scope.repo(), scope.branch(), scope.commit());
        return transactions.execute(status -> {
            // Hold the binding lock only for publication; inference is already complete.
            scoped("SELECT r.account_id " + BINDING + " AND s.pipeline = :pipeline FOR UPDATE OF r", scope)
                .param("pipeline", snapshot.pipeline()).query(Long.class).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
            String latest = scoped("SELECT s.pipeline " + BINDING + PREFERRED, scope).query(String.class).single();
            if (!latest.equals(snapshot.pipeline())) throw new ResponseStatusException(HttpStatus.CONFLICT, "The snapshot pipeline changed during encoding");
            if (job != null) {
                int owned = scoped("DELETE FROM semantic_backfill_attempts t USING accounts a, repository_connections r " + """
                    WHERE r.account_id = a.id AND a.email = :email AND a.email_verified_at IS NOT NULL AND NOT r.private_repository
                      AND (r.account_id,r.github_repository_id,r.branch) = (t.account_id,t.github_repository_id,t.branch)
                      AND r.github_repository_id = :repo AND r.branch = :branch AND r.full_name = :name
                      AND r.active_commit_sha = :commit AND t.commit_sha = :commit AND r.active_pipeline = :pipeline
                      AND t.pipeline = :pipeline AND t.model_profile = :profile AND t.claim_id = :claim AND t.retry_after > clock_timestamp()
                    """, scope).param("claim", job.claim()).param("pipeline", job.pipeline()).param("profile", storageProfile(job.model())).update();
                if (owned != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "The semantic backfill claim changed");
            }
            var inserted = scoped("""
                INSERT INTO semantic_snapshot_profiles(account_id, github_repository_id, branch, commit_sha, pipeline, model_profile,
                    dimensions, passages, partial) SELECT s.account_id, :repo, :branch, :commit, :pipeline, :profile, :dim, :count, :partial
                """ + BINDING + " AND s.pipeline = :pipeline ON CONFLICT DO NOTHING RETURNING id", scope)
                .param("pipeline", snapshot.pipeline()).param("profile", storageProfile(output.profile())).param("dim", output.vectors().getFirst().length)
                .param("count", coverage.passages()).param("partial", coverage.partial()).query(Long.class).optional();
            if (inserted.isPresent()) for (int i = 0; i < passages.size(); i++) {
                var item = passages.get(i);
                jdbc.sql("INSERT INTO semantic_passages(profile_id, ordinal, path, start_line, end_line, excerpt, embedding) VALUES (?, ?, ?, ?, ?, ?, CAST(? AS public.vector))")
                    .params(inserted.get(), i, item.path(), item.startLine(), item.endLine(), item.excerpt(), Arrays.toString(output.vectors().get(i))).update();
            }
            return coverage;
        });
    }

    static String storageProfile(String model) {
        return model + ":file-round-robin-v1";
    }

    static PassageCoverage collectPassages(FileExcerpt[] files) {
        var passages = new ArrayList<Passage>();
        var next = new java.util.ArrayDeque<FileLines>();
        boolean partial = false;
        for (var file : files) {
            if (file.excerpt() == null) {
                partial = true;
                continue;
            }
            partial |= file.truncated();
            var lines = file.excerpt().lines().toList();
            if (!lines.isEmpty()) next.add(new FileLines(file.path(), lines, 0));
        }
        while (!next.isEmpty() && passages.size() < 256) {
            var file = next.remove();
            int first = file.start();
            int last = Math.min(first + 12, file.lines().size());
            String excerpt = String.join("\n", file.lines().subList(first, last));
            if (last < file.lines().size()) next.add(new FileLines(file.path(), file.lines(), last));
            if (excerpt.codePointCount(0, excerpt.length()) > 1800) {
                excerpt = excerpt.substring(0, excerpt.offsetByCodePoints(0, 1800));
                last = first + (int) excerpt.chars().filter(ch -> ch == '\n').count() + 1;
                partial = true;
            }
            if (!excerpt.isBlank()) passages.add(new Passage(file.path(), first + 1, last, excerpt));
        }
        return new PassageCoverage(List.copyOf(passages), partial || !next.isEmpty());
    }

    private record FileLines(String path, List<String> lines, int start) {}
    record PassageCoverage(List<Passage> passages, boolean partial) {}

    Results search(String email, long repo, String branch, String commit, String query, int limit) {
        return retrieve(email, repo, branch, commit, query, limit, (scope, results) -> results);
    }

    HybridRetrieval.Results hybridSearch(String email, long repo, String branch, String commit, String query,
                                         int limit, int maxEvidenceBytes) {
        if (query == null || query.length() > 200 || limit < 1 || limit > 20 || maxEvidenceBytes < 64 || maxEvidenceBytes > 8192) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid hybrid search bounds");
        }
        return retrieve(email, repo, branch, commit, query, 20, (scope, vector) ->
            scoped("""
                SELECT (s.snapshot->'files')::text, (s.snapshot->'edges')::text, (s.snapshot->'unresolved_imports')::text
                """ + BINDING + " AND s.pipeline = :pipeline", scope).param("pipeline", vector.coverage().pipeline())
                .query((row, i) -> {
                    var files = json.readTree(row.getString(1));
                    var lexical = RepositorySearch.search(files, row.getString(2), row.getString(3), query, "", RepositorySearch.Scope.ALL, 0);
                    return HybridRetrieval.fuse(files, lexical, vector, limit, maxEvidenceBytes);
                }).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT)));
    }

    private <T> T retrieve(String email, long repo, String branch, String commit, String query, int limit,
                           java.util.function.BiFunction<Scope, Results, T> assemble) {
        if (query == null || query.isBlank() || query.length() > 1000 || limit < 1 || limit > 20) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        authorize(email, repo, branch, commit);
        var output = encoder.encode("query", List.of(query));
        var vector = output.vectors().getFirst();
        var scope = authorize(email, repo, branch, commit);
        return transactions.execute(status -> {
            var profile = scoped("WITH pinned AS (SELECT s.account_id, s.github_repository_id, s.branch, s.commit_sha, s.pipeline "
                + BINDING + PREFERRED + " FOR SHARE OF r) " + """
                SELECT p.id, p.dimensions, p.pipeline, p.passages, p.partial FROM semantic_snapshot_profiles p
                JOIN pinned USING (account_id, github_repository_id, branch, commit_sha, pipeline)
                WHERE p.model_profile IN (:profile, :previousProfile)
                ORDER BY (p.model_profile = :profile) DESC LIMIT 1
                """, scope)
                .param("profile", storageProfile(output.profile())).param("previousProfile", output.profile()).query((row, i) -> new Profile(row.getLong("id"), row.getInt("dimensions"),
                    new Coverage(commit, row.getString("pipeline"), output.profile(), row.getInt("passages"), row.getBoolean("partial")))).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Build this snapshot with the configured model profile"));
            if (profile.dimensions() != vector.length) throw new ResponseStatusException(HttpStatus.CONFLICT, "Model dimension differs from the published profile");
            var hits = jdbc.sql("""
                SELECT path,start_line,end_line,excerpt,embedding OPERATOR(public.<=>) CAST(:vector AS public.vector) AS distance
                FROM semantic_passages WHERE profile_id=:profile ORDER BY distance, path, start_line, ordinal LIMIT :limit
                """).param("profile", profile.id()).param("vector", Arrays.toString(vector)).param("limit", limit)
                .query((row, i) -> new Hit(row.getString("path"), row.getInt("start_line"), row.getInt("end_line"), row.getString("excerpt"), 1 - row.getDouble("distance"))).list();
            return assemble.apply(scope, new Results(profile.coverage(), hits));
        });
    }
}
