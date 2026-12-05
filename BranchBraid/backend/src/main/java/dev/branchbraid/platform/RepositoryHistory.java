package dev.branchbraid.platform;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class RepositoryHistory {
    private static final int WINDOW = 24;
    private static final int MAX_FILES = 80;
    private static final int WARMUP = 5;
    private final GitHubClient github;
    private final RepositoryIndexing indexing;

    RepositoryHistory(GitHubClient github, RepositoryIndexing indexing) {
        this.github = github;
        this.indexing = indexing;
    }

    List<Revision> revisions(String email, long repositoryId, String branch, String commit, GitHubClient.Access access) {
        var target = indexing.find(email, repositoryId, branch);
        if (!target.commit().equals(commit)) throw new ResponseStatusException(HttpStatus.CONFLICT);
        if (target.privateRepository() && access == null) throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED);
        var token = target.privateRepository() ? access : null;
        var repository = github.repository(token, repositoryId, target.fullName());
        if (repository.nonPublic() != target.privateRepository()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);

        var indexed = new HashMap<String, GitHubClient.HistoryCommit>();
        for (var item : github.history(token, repository, commit, WINDOW)) indexed.put(item.sha(), item);
        var revisions = new ArrayList<Revision>();
        for (var item = indexed.get(commit); item != null && item.parents() != null;) {
            var parents = item.parents();
            if (parents.size() <= 1) {
                var files = github.commitFiles(token, repository, item.sha());
                if (files.size() <= MAX_FILES) {
                    var paths = files.stream()
                        .filter(file -> file.path() != null && !file.path().isBlank())
                        .map(GitHubClient.PullFile::path).distinct().sorted().toList();
                    if (!paths.isEmpty()) revisions.add(new Revision(item.sha(), paths));
                }
            }
            if (parents.isEmpty()) break;
            item = indexed.remove(parents.getFirst().sha());
        }
        Collections.reverse(revisions);
        return revisions;
    }

    static Evaluation evaluate(List<Revision> history) {
        var touches = new HashMap<String, Integer>();
        var pairs = new HashMap<String, Map<String, Integer>>();
        var weights = new double[2];
        double learned = 0, cochange = 0, frequency = 0;
        int cases = 0;
        for (int position = 0; position < history.size(); position++) {
            var paths = history.get(position).files();
            var anchor = paths.getFirst();
            var truth = paths.subList(1, paths.size());
            var observedPairs = pairs.getOrDefault(anchor, Map.of());
            var candidates = touches.keySet().stream().filter(path -> !path.equals(anchor)).sorted().toList();
            if (position >= WARMUP && !truth.isEmpty()) {
                learned += recall(candidates, truth, path -> weights[0] * signal(observedPairs, path)
                    + weights[1] * signal(touches, path));
                cochange += recall(candidates, truth, path -> signal(observedPairs, path));
                frequency += recall(candidates, truth, path -> signal(touches, path));
                cases++;
            }
            var negatives = candidates.stream().filter(path -> !truth.contains(path)).limit(40).toList();
            for (var positive : truth) {
                if (!touches.containsKey(positive)) continue;
                for (var negative : negatives) {
                    double[] difference = {signal(observedPairs, positive) - signal(observedPairs, negative),
                        signal(touches, positive) - signal(touches, negative)};
                    double margin = weights[0] * difference[0] + weights[1] * difference[1];
                    double update = 0.05 / (1 + Math.exp(margin));
                    for (int feature = 0; feature < weights.length; feature++) weights[feature] += update * difference[feature];
                }
            }
            for (var path : paths) {
                touches.merge(path, 1, Integer::sum);
                var neighbors = pairs.computeIfAbsent(path, key -> new HashMap<>());
                for (var related : paths) {
                    if (!path.equals(related)) neighbors.merge(related, 1, Integer::sum);
                }
            }
        }
        return new Evaluation(history.size(), Math.min(history.size(), WARMUP), cases, 5,
            cases == 0 ? List.of() : List.of(new Metric("Pairwise logistic ranker", learned / cases),
                new Metric("Historical co-change", cochange / cases), new Metric("File change frequency", frequency / cases)));
    }

    private static double signal(Map<String, Integer> counts, String path) {
        return Math.log1p(counts.getOrDefault(path, 0));
    }

    private static double recall(List<String> candidates, List<String> truth, java.util.function.ToDoubleFunction<String> score) {
        return candidates.stream().sorted(Comparator.comparingDouble(score).reversed()).limit(5)
            .filter(truth::contains).count() / (double) truth.size();
    }

    static Hotspots hotspots(List<Revision> history) {
        int window = Math.min(10, history.size() / 2);
        int recentWindow = history.size() == 1 ? 1 : window;
        int start = history.size() - window - recentWindow;
        var counts = new LinkedHashMap<String, int[]>();
        for (int index = start; index < history.size(); index++) {
            int period = index < start + window ? 0 : 1;
            for (var file : history.get(index).files()) counts.computeIfAbsent(file, key -> new int[2])[period]++;
        }
        var files = counts.entrySet().stream().map(entry -> new Hotspot(entry.getKey(), entry.getValue()[0], entry.getValue()[1]))
            .sorted(Comparator.comparingInt(Hotspot::recent).reversed()
                .thenComparing(Comparator.comparingInt(Hotspot::previous).reversed()).thenComparing(Hotspot::file))
            .limit(25).toList();
        return new Hotspots(history.size(), window, recentWindow, files);
    }

    record Revision(String sha, List<String> files) {}
    record Metric(String name, double recall) {}
    record Evaluation(int commits, int warmup, int cases, int k, List<Metric> metrics) {}
    record Hotspot(String file, int previous, int recent) {}
    record Hotspots(int commits, int window, int recentWindow, List<Hotspot> files) {}
}
