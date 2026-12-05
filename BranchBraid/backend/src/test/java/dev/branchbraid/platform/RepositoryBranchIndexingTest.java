package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class RepositoryBranchIndexingTest {
    @Test
    void pinsAndProcessesEachBranchEvenWhenOneFails() throws InterruptedException {
        var index = mock(RepositoryIndexing.class);
        var connections = mock(RepositoryConnections.class);
        var github = mock(GitHubClient.class);
        var billing = mock(AccountBilling.class);
        var service = new RepositoryBranchIndexing(index, connections, github, billing);
        String email = "owner@example.test";
        String name = "owner/example";
        var repo = new GitHubClient.Repository(7, "example", new GitHubClient.Account(10, "owner"),
            name, false, "main", "public");
        String initial = "a".repeat(40);
        String main = "b".repeat(40);
        String feature = "c".repeat(40);
        var selected = new RepositoryIndexing.Target(2, 7, "main", name, initial, false);
        var mainTarget = new RepositoryIndexing.Target(2, 7, "main", name, main, false);
        var featureTarget = new RepositoryIndexing.Target(2, 7, "feature/ui", name, feature, false);
        when(index.find(email, 7, "main")).thenReturn(selected);
        when(github.repository(null, 7, name)).thenReturn(repo);
        when(github.branchHeads(null, repo)).thenReturn(List.of(
            new GitHubClient.BranchHead("main", new GitHubClient.Commit(main)),
            new GitHubClient.BranchHead("feature/ui", new GitHubClient.Commit(feature))));
        when(connections.beginObservation()).thenReturn(23L);
        when(connections.save(email, repo, "main", main, 23L)).thenReturn(1L);
        when(connections.save(email, repo, "feature/ui", feature, 23L)).thenReturn(1L);
        when(index.indexBranch(email, mainTarget, null))
            .thenReturn(new RepositoryIndexing.Status("failed", main, null, "Example failure"));
        when(index.indexBranch(email, featureTarget, null))
            .thenReturn(new RepositoryIndexing.Status("ready", feature, null, null));
        try {
            service.start(email, 7, "main", null);
            RepositoryBranchIndexing.Report result = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                var report = service.status(email, 7, "main", null);
                if (report.state().equals("partial")) {
                    result = report;
                    break;
                }
                Thread.sleep(10);
            }
            assertNotNull(result);
            assertEquals(2, result.total());
            assertEquals(List.of("failed", "ready"), result.branches().stream()
                .map(RepositoryBranchIndexing.BranchResult::state).toList());
            verify(connections).save(email, repo, "main", main, 23L);
            verify(connections).save(email, repo, "feature/ui", feature, 23L);
        } finally {
            service.stop();
        }
    }
}
