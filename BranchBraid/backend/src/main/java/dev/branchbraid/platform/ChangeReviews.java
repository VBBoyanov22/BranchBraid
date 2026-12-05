package dev.branchbraid.platform;

import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.ObjectMapper;

@Service
class ChangeReviews {
    private static final int IMPORT_LIMIT = 100;
    private final RepositoryIndexing indexing;
    private final GitHubClient github;
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    ChangeReviews(RepositoryIndexing indexing, GitHubClient github, JdbcClient jdbc, ObjectMapper json) {
        this.indexing = indexing;
        this.github = github;
        this.jdbc = jdbc;
        this.json = json;
    }

    PullPage list(String email, long id, String branch, int page, GitHubClient.Access access) {
        if (page < 1 || page > 100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var scope = scope(email, id, branch, access);
        var items = github.pullRequests(scope.access(), scope.repository(), branch, page);
        var pulls = items.stream().filter(pull -> pull.base() != null && branch.equals(pull.base().ref()))
            .map(pull -> summary(scope, pull.number(), pull.title(), pull.state(), pull.draft())).toList();
        return new PullPage(pulls, items.size() == 25 && page < 100);
    }

    Report review(String email, long id, String branch, int number, GitHubClient.Access access) {
        if (number < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var scope = scope(email, id, branch, access);
        var pull = github.pullRequest(scope.access(), scope.repository(), number);
        if (pull.number() != number || pull.base() == null || !branch.equals(pull.base().ref())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (!validRef(pull.base()) || !validRef(pull.head())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        }

        var files = github.pullFiles(scope.access(), scope.repository(), number);
        var latest = github.pullRequest(scope.access(), scope.repository(), number);
        if (!pull.base().equals(latest.base()) || !pull.head().equals(latest.head())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Pull request changed while loading");
        }

        var changed = new HashSet<String>();
        for (var file : files) {
            changed.add(file.path());
            if (file.previousPath() != null) changed.add(file.previousPath());
        }
        var edges = imports(scope.target(), pull.base().sha(), changed);
        var findings = edges == null ? List.<ImportEvidence>of() : edges.stream().limit(IMPORT_LIMIT).toList();
        var tests = new LinkedHashMap<String, TestSuggestion>();
        for (var file : files) {
            if (isTest(file.path()) && !"removed".equals(file.status())) {
                tests.put(file.path(), new TestSuggestion(file.path(), "Changed in this pull request"));
            }
        }
        for (var edge : findings) {
            if (isTest(edge.file())) {
                String reason = edge.via() == null
                    ? "Imports " + edge.target() + " at line " + edge.line()
                    : "Reaches " + edge.target() + " through " + edge.via().file();
                tests.putIfAbsent(edge.file(), new TestSuggestion(edge.file(), reason));
            }
        }

        var changes = files.stream().sorted(Comparator.comparing(GitHubClient.PullFile::path))
            .map(file -> new FileChange(file.path(), file.previousPath(), file.status(), file.additions(),
                file.deletions(), preview(file.patch()))).toList();
        return new Report(summary(scope, latest.number(), latest.title(), latest.state(), latest.draft()), pull.head().ref(), pull.base().ref(), pull.head().sha(),
            pull.base().sha(), latest.changedFiles(), changes, files.size() < latest.changedFiles(),
            findings, edges != null, edges != null && edges.size() > IMPORT_LIMIT,
            tests.values().stream().limit(30).toList(), github.checkStatus(scope.access(), scope.repository(), pull.head().sha()));
    }

    private Scope scope(String email, long id, String branch, GitHubClient.Access access) {
        var target = indexing.find(email, id, branch);
        if (target.privateRepository() && access == null) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "Reconnect GitHub to review this repository");
        }
        var token = target.privateRepository() ? access : null;
        var repository = github.repository(token, id, target.fullName());
        if (repository.nonPublic() != target.privateRepository()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return new Scope(target, repository, token);
    }

    // A PR base remains usable across refreshes while the binding and its current visibility authorize it.
    private List<ImportEvidence> imports(RepositoryIndexing.Target target, String baseSha, Set<String> changed) {
        var payload = jdbc.sql("""
            SELECT COALESCE((
                WITH edges AS MATERIALIZED (
                    SELECT e->>'source' AS file, e->>'target' AS target,
                           (e#>>'{span,start_line}')::int AS line, e->>'import' AS reference
                    FROM jsonb_array_elements(i.snapshot->'edges') e
                ), direct AS (
                    SELECT * FROM edges
                    WHERE jsonb_exists(CAST(:changed AS jsonb), target)
                      AND NOT jsonb_exists(CAST(:changed AS jsonb), file)
                ), paths AS (
                    SELECT file, target, line, reference, NULL::jsonb AS via, 1 AS distance FROM direct
                    UNION ALL
                    SELECT e.file, d.target, e.line, e.reference, to_jsonb(d), 2
                    FROM edges e JOIN direct d ON e.target = d.file
                    WHERE e.file <> d.file
                      AND NOT jsonb_exists(CAST(:changed AS jsonb), e.file)
                ), best AS (
                    SELECT DISTINCT ON (file) file, target, line, reference, via, distance
                    FROM paths
                    ORDER BY file, distance, target, line, reference, via
                )
                SELECT jsonb_agg(to_jsonb(impact) - 'distance' ORDER BY distance, file)
                FROM (SELECT * FROM best ORDER BY distance, file LIMIT :limit) impact
            ), '[]'::jsonb)::text
            FROM repository_published_snapshots i JOIN repository_connections r USING (account_id, github_repository_id, branch)
            WHERE i.account_id = :account AND i.github_repository_id = :repo AND i.branch = :branch
              AND i.commit_sha = :commit AND i.private_repository = r.private_repository
              AND r.full_name = :name AND r.private_repository = :privateRepo
              AND i.pipeline IN (:pipeline, 'polyglot-v3', 'polyglot-v2')
            ORDER BY (i.commit_sha = r.active_commit_sha AND i.pipeline = r.active_pipeline) DESC,
                (i.pipeline = :pipeline) DESC, i.published_at DESC, i.pipeline DESC LIMIT 1
            """)
            .param("changed", json.writeValueAsString(changed)).param("limit", IMPORT_LIMIT + 1)
            .param("account", target.accountId()).param("repo", target.repositoryId()).param("branch", target.branch())
            .param("commit", baseSha).param("name", target.fullName()).param("privateRepo", target.privateRepository())
            .param("pipeline", SnapshotWorker.PIPELINE).query(String.class).optional();
        return payload.map(value -> List.of(json.readValue(value, ImportEvidence[].class))).orElse(null);
    }

    private static PullSummary summary(Scope scope, int number, String title, String state, boolean draft) {
        String url = UriComponentsBuilder.fromUriString("https://github.com")
            .pathSegment(scope.repository().owner().login(), scope.repository().name(), "pull", String.valueOf(number))
            .build().encode().toUriString();
        return new PullSummary(number, title, state, draft, url);
    }

    private static boolean validRef(GitHubClient.PullRef ref) {
        return ref != null && ref.ref() != null && ref.sha() != null && ref.sha().matches("[a-f0-9]{40}");
    }

    private static String preview(String patch) {
        if (patch == null) return null;
        return patch.length() <= 3_000 ? patch : patch.substring(0, 3_000) + "\n…";
    }

    static boolean isTest(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        String[] parts = lower.split("/");
        String file = parts[parts.length - 1];
        for (int index = 0; index < parts.length - 1; index++) {
            if (List.of("test", "tests", "__tests__", "spec", "specs").contains(parts[index])) return true;
        }
        return file.startsWith("test_") || file.contains(".test.") || file.contains(".spec.")
            || file.matches(".+_(test|spec)\\.[^.]+")
            || path.matches(".*(?:Test|Tests|TestCase|Spec)\\.(?:java|kt|cs|swift|scala)");
    }

    private record Scope(RepositoryIndexing.Target target, GitHubClient.Repository repository, GitHubClient.Access access) {}
    record PullSummary(int number, String title, String state, boolean draft, String url) {}
    record PullPage(List<PullSummary> pulls, boolean hasMore) {}
    record FileChange(String path, String previousPath, String status, int additions, int deletions, String patch) {}
    record ImportStep(String file, String target, int line, String reference) {}
    record ImportEvidence(String file, String target, int line, String reference, ImportStep via) {}
    record TestSuggestion(String path, String reason) {}
    record Report(PullSummary pull, String headBranch, String baseBranch, String headSha, String baseSha, int changedFileCount,
                  List<FileChange> changes, boolean changesTruncated, List<ImportEvidence> findings,
                  boolean baseIndexed, boolean importsTruncated, List<TestSuggestion> tests, String checks) {}
}
