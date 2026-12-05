package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class ChangeReviewsTest {
    private static final String EMAIL = "owner@example.test";
    private static final String NAME = "team/project";
    private static final String BASE = "a".repeat(40);
    private static final String HEAD = "b".repeat(40);
    private static final GitHubClient.PullRef MAIN = new GitHubClient.PullRef("main", BASE);
    private static final GitHubClient.PullRef FEATURE = new GitHubClient.PullRef("feature", HEAD);
    private final GitHubClient github = mock(GitHubClient.class);
    private final RepositoryIndexing indexing = mock(RepositoryIndexing.class);
    private final JdbcClient jdbc = mock(JdbcClient.class);
    private final ChangeReviews reviews = new ChangeReviews(indexing, github, jdbc, JsonMapper.builder().build());

    @Test
    void reportsChangedFilesAndPinnedImportEvidenceAndDeduplicatesTests() {
        var repository = connect(BASE, false);
        var pull = new GitHubClient.PullRequest(12, "Rename session helper", "open", false, MAIN, FEATURE, 2);
        when(github.pullRequest(null, repository, 12)).thenReturn(pull);
        when(github.pullFiles(null, repository, 12)).thenReturn(List.of(
            new GitHubClient.PullFile("src/session.py", "src/old_session.py", "renamed", 1, 1, "+new"),
            new GitHubClient.PullFile("tests/test_session.py", null, "modified", 2, 1, null)));
        when(github.checkStatus(null, repository, HEAD)).thenReturn("passed");

        var query = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        when(jdbc.sql(anyString())).thenReturn(query);
        @SuppressWarnings("unchecked")
        JdbcClient.MappedQuerySpec<String> result = mock(JdbcClient.MappedQuerySpec.class);
        when(query.query(String.class)).thenReturn(result);
        when(result.optional()).thenReturn(Optional.of("""
            [{"file":"tests/test_routes.py","target":"src/old_session.py","line":19,"reference":"old_session"},
             {"file":"tests/test_api.py","target":"src/old_session.py","line":4,"reference":"routes",
              "via":{"file":"tests/test_routes.py","target":"src/old_session.py","line":19,"reference":"old_session"}}]
            """));

        var report = reviews.review(EMAIL, 42, "main", 12, null);
        assertEquals("https://github.com/team/project/pull/12", report.pull().url());
        assertTrue(report.baseIndexed());
        assertEquals(List.of("tests/test_session.py", "tests/test_routes.py", "tests/test_api.py"),
            report.tests().stream().map(ChangeReviews.TestSuggestion::path).toList());
        assertEquals(19, report.findings().getFirst().line());
        assertEquals("tests/test_routes.py", report.findings().get(1).via().file());
        assertEquals("Reaches src/old_session.py through tests/test_routes.py", report.tests().get(2).reason());
        assertEquals("+new", report.changes().getFirst().patch());
        assertEquals("passed", report.checks());
        verify(query).param("account", 7L);
        verify(query).param("commit", BASE);
    }

    @Test
    void refusesPrivateReadsWithoutGitHubAuthorization() {
        connect(BASE, true);
        var failure = assertThrows(ResponseStatusException.class, () -> reviews.list(EMAIL, 42, "main", 1, null));
        assertEquals(412, failure.getStatusCode().value());
        verifyNoInteractions(github, jdbc);
    }

    @Test
    void rejectsPullRequestHeadChangesBeforeReadingEvidence() {
        var repository = connect(BASE, false);
        when(github.pullRequest(null, repository, 12)).thenReturn(
            new GitHubClient.PullRequest(12, "Change", "open", false, MAIN, FEATURE, 1),
            new GitHubClient.PullRequest(12, "Change", "open", false, MAIN,
                new GitHubClient.PullRef("feature", "c".repeat(40)), 1));
        var failure = assertThrows(ResponseStatusException.class, () -> reviews.review(EMAIL, 42, "main", 12, null));
        assertEquals(409, failure.getStatusCode().value());
        verifyNoInteractions(jdbc);
    }

    @Test
    void checksRetainedSnapshotsWhenThePrBaseDiffersFromTheDesiredCommit() {
        var repository = connect("c".repeat(40), false);
        when(github.pullRequest(null, repository, 12)).thenReturn(
            new GitHubClient.PullRequest(12, "Change", "open", false, MAIN, FEATURE, 1));
        var query = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        when(jdbc.sql(anyString())).thenReturn(query);
        @SuppressWarnings("unchecked")
        JdbcClient.MappedQuerySpec<String> result = mock(JdbcClient.MappedQuerySpec.class);
        when(query.query(String.class)).thenReturn(result);
        when(result.optional()).thenReturn(Optional.empty(), Optional.of("[]"));
        assertFalse(reviews.review(EMAIL, 42, "main", 12, null).baseIndexed());
        assertTrue(reviews.review(EMAIL, 42, "main", 12, null).baseIndexed());
        verify(query, times(2)).param("commit", BASE);
    }

    private GitHubClient.Repository connect(String commit, boolean privateRepo) {
        var repository = new GitHubClient.Repository(42, "project", new GitHubClient.Account(1, "team"),
            NAME, privateRepo, "main", privateRepo ? "private" : "public");
        when(indexing.find(EMAIL, 42, "main")).thenReturn(new RepositoryIndexing.Target(7, 42, "main", NAME, commit, privateRepo));
        if (!privateRepo) when(github.repository(null, 42, NAME)).thenReturn(repository);
        return repository;
    }
}
