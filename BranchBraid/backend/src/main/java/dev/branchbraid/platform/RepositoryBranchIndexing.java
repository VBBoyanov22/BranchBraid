package dev.branchbraid.platform;

import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class RepositoryBranchIndexing {
    private final RepositoryIndexing indexing;
    private final RepositoryConnections connections;
    private final GitHubClient github;
    private final AccountBilling billing;
    private final ConcurrentHashMap<Key, Run> runs = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
        0, 1, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), Thread.ofPlatform().name("branch-indexing-", 0).factory());

    RepositoryBranchIndexing(RepositoryIndexing indexing, RepositoryConnections connections, GitHubClient github,
                             AccountBilling billing) {
        this.indexing = indexing;
        this.connections = connections;
        this.github = github;
        this.billing = billing;
    }

    Report status(String email, long repositoryId, String branch, GitHubClient.Access access) {
        var target = indexing.find(email, repositoryId, branch);
        if (target.privateRepository() && access == null) return report("reauthorize", null);
        indexing.verifyPrivateMetadata(email, target, access);
        var run = runs.get(new Key(target.accountId(), repositoryId));
        return run == null ? report("idle", null) : run.report;
    }

    Report start(String email, long repositoryId, String branch, GitHubClient.Access access) {
        var target = indexing.find(email, repositoryId, branch);
        if (target.privateRepository() && access == null) return report("reauthorize", null);
        indexing.verifyPrivateMetadata(email, target, access);
        var key = new Key(target.accountId(), repositoryId);
        runs.entrySet().removeIf(entry -> entry.getValue().finishedBefore(Instant.now().minusSeconds(3600)));

        var run = new Run();
        var current = runs.compute(key, (id, previous) -> previous != null && previous.active() ? previous : run);
        if (current != run) return current.report;

        try {
            executor.execute(() -> indexAll(email, target, target.privateRepository() ? access : null, run));
        } catch (RejectedExecutionException full) {
            run.finish(report("failed", "Another all-branches run is active. Try again shortly."));
        }
        return run.report;
    }

    private void indexAll(String email, RepositoryIndexing.Target target, GitHubClient.Access access, Run run) {
        var completed = new ArrayList<BranchResult>();
        List<GitHubClient.BranchHead> heads = List.of();
        try {
            var repository = github.repository(access, target.repositoryId(), target.fullName());
            if (repository.nonPublic() != target.privateRepository()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            long observation = connections.beginObservation();
            heads = github.branchHeads(access, repository);
            for (var head : heads) {
                if (Thread.currentThread().isInterrupted()) {
                    run.finish(new Report("failed", heads.size(), null, List.copyOf(completed), "The run was interrupted."));
                    return;
                }
                run.report = new Report("running", heads.size(), head.name(), List.copyOf(completed), null);
                if (repository.nonPublic() && (!access.expiresAt().isAfter(Instant.now()) || !billing.privateAccess(email))) {
                    run.finish(new Report("failed", heads.size(), null, List.copyOf(completed), "GitHub access expired. Reconnect and retry."));
                    return;
                }
                String sha = head.commit().sha();
                long generation = connections.save(email, repository, head.name(), sha, observation);
                if (generation == 0) {
                    completed.add(new BranchResult(head.name(), sha, "superseded", null));
                    continue;
                }
                var pinned = new RepositoryIndexing.Target(target.accountId(), target.repositoryId(), head.name(),
                    repository.fullName(), sha, repository.nonPublic(), generation);
                var status = indexing.indexBranch(email, pinned, access);
                completed.add(new BranchResult(head.name(), sha, status.state(), status.failure()));
            }
            boolean ready = completed.stream().allMatch(branch -> branch.state().equals("ready"));
            run.finish(new Report(ready ? "ready" : "partial", heads.size(), null, List.copyOf(completed), null));
        } catch (RuntimeException failure) {
            run.finish(new Report("failed", heads.size(), null, List.copyOf(completed),
                "Could not finish scanning GitHub branches. Check repository access and try again."));
        }
    }

    private static Report report(String state, String failure) {
        return new Report(state, 0, null, List.of(), failure);
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }

    record Report(String state, int total, String currentBranch, List<BranchResult> branches, String failure) {}
    record BranchResult(String branch, String commit, String state, String failure) {}
    private record Key(long accountId, long repositoryId) {}

    private static final class Run {
        volatile Report report = report("discovering", null);
        volatile Instant finishedAt;

        boolean active() {
            return finishedAt == null;
        }

        boolean finishedBefore(Instant cutoff) {
            return finishedAt != null && finishedAt.isBefore(cutoff);
        }

        void finish(Report result) {
            report = result;
            finishedAt = Instant.now();
        }
    }
}
