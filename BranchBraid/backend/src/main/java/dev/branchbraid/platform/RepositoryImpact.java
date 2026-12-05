package dev.branchbraid.platform;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;

final class RepositoryImpact {
    private static final int MAX_DEPTH = 3;
    private static final int MAX_FILES = 50;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Comparator<Step> STEP_ORDER = Comparator.comparing(Step::source)
        .thenComparing(Step::target).thenComparingInt(Step::line).thenComparing(Step::reference);

    private RepositoryImpact() {}

    static Report analyze(String edges, String selected) {
        var importers = new HashMap<String, Map<String, Step>>();
        for (var edge : JSON.readTree(edges)) {
            String source = edge.path("source").asString();
            String target = edge.path("target").asString();
            int line = edge.path("span").path("start_line").asInt();
            if (source.isEmpty() || target.isEmpty() || source.equals(target) || line < 1) continue;
            var step = new Step(source, target, line, edge.path("import").asString());
            importers.computeIfAbsent(target, key -> new HashMap<>()).merge(source, step,
                (first, next) -> STEP_ORDER.compare(first, next) <= 0 ? first : next);
        }
        var suggestions = importers.entrySet().stream()
            .map(entry -> new Suggestion(entry.getKey(), entry.getValue().size()))
            .sorted(Comparator.comparingInt(Suggestion::direct).reversed().thenComparing(Suggestion::path))
            .limit(6).toList();
        String file = selected == null && !suggestions.isEmpty() ? suggestions.getFirst().path() : selected;
        if (file == null) return new Report(null, MAX_DEPTH, suggestions, List.of(), 0, 0, 0);
        return trace(importers, file, suggestions);
    }

    private static Report trace(Map<String, Map<String, Step>> importers, String file, List<Suggestion> suggestions) {
        var seen = new LinkedHashMap<String, Trace>();
        var next = new ArrayDeque<Trace>();
        var root = new Trace(file, List.of(), false);
        seen.put(file, root);
        next.add(root);
        while (!next.isEmpty()) {
            var current = next.remove();
            if (current.steps().size() == MAX_DEPTH) continue;
            var parents = importers.getOrDefault(current.path(), Map.of()).values().stream().sorted(STEP_ORDER).toList();
            for (var step : parents) {
                if (seen.containsKey(step.source())) continue;
                var steps = new ArrayList<Step>();
                steps.add(step);
                steps.addAll(current.steps());
                var trace = new Trace(step.source(), List.copyOf(steps), ChangeReviews.isTest(step.source()));
                seen.put(step.source(), trace);
                next.add(trace);
            }
        }
        seen.remove(file);
        int direct = importers.getOrDefault(file, Map.of()).size();
        int tests = (int) seen.values().stream().filter(Trace::test).count();
        var traces = seen.values().stream().limit(MAX_FILES).toList();
        // Keep a connected test visible even when the first 50 results are production files.
        if (tests > 0 && traces.stream().noneMatch(Trace::test)) {
            var visible = new ArrayList<>(traces.subList(0, MAX_FILES - 1));
            seen.values().stream().filter(Trace::test).findFirst().ifPresent(visible::add);
            traces = List.copyOf(visible);
        }
        return new Report(file, MAX_DEPTH, suggestions, traces, direct, seen.size() - direct, tests);
    }

    record Suggestion(String path, int direct) {}
    record Step(String source, String target, int line, String reference) {}
    record Trace(String path, List<Step> steps, boolean test) {}
    record Report(String file, int depth, List<Suggestion> suggestions, List<Trace> traces,
                  int direct, int indirect, int tests) {}
}
