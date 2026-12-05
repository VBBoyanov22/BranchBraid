package dev.branchbraid.platform;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** File-level reciprocal rank fusion. Multiple passages from one file contribute one vote per channel. */
final class HybridRetrieval {
    private static final int RRF_K = 60;
    private static final int MAX_EXCERPT_BYTES = 640;

    record Evidence(String kind, int startLine, int endLine, String text) {}
    record Hit(String path, Integer lexicalRank, Integer vectorRank, double score, List<Evidence> evidence) {}
    record Results(SemanticRetrieval.Coverage coverage, List<Hit> hits, int evidenceBytes, int maxEvidenceBytes,
                   boolean lexicalCoverageComplete) {}

    private static class Candidate {
        final String path;
        Integer lexicalRank;
        Integer vectorRank;
        Evidence lexical;
        Evidence vector;

        Candidate(String path) { this.path = path; }
        double score() { return vote(lexicalRank) + vote(vectorRank); }
        private static double vote(Integer rank) { return rank == null ? 0 : 1.0 / (RRF_K + rank); }
    }

    static Results fuse(JsonNode files, RepositorySearch.Results lexical, SemanticRetrieval.Results vector,
                        int limit, int maxEvidenceBytes) {
        Map<String, Candidate> candidates = new HashMap<>();
        Map<String, String> excerpts = new HashMap<>();
        for (var file : files) excerpts.put(file.path("path").asString(), file.path("source_excerpt").asString(""));
        int rank = 0;
        for (var file : lexical.files()) {
            var candidate = candidates.computeIfAbsent(file.path(), Candidate::new);
            if (candidate.lexicalRank != null) continue;
            candidate.lexicalRank = ++rank;
            candidate.lexical = lexicalEvidence(file, excerpts.getOrDefault(file.path(), ""));
        }

        rank = 0;
        for (var hit : vector.hits()) {
            var candidate = candidates.computeIfAbsent(hit.path(), Candidate::new);
            if (candidate.vectorRank != null) continue;
            candidate.vectorRank = ++rank;
            candidate.vector = new Evidence("passage", hit.startLine(), hit.endLine(), hit.excerpt());
        }
        var ranked = candidates.values().stream().sorted(Comparator.comparingDouble(Candidate::score).reversed()
            .thenComparing(candidate -> candidate.path)).toList();
        var hits = new ArrayList<Hit>();
        int remaining = maxEvidenceBytes;
        for (var candidate : ranked) {
            if (hits.size() == limit || remaining == 0) break;
            var evidence = new ArrayList<Evidence>();
            for (var item : new Evidence[]{candidate.lexical, candidate.vector}) {
                if (item == null || evidence.stream().anyMatch(existing -> existing.startLine() == item.startLine()
                        && existing.endLine() == item.endLine())) continue;
                var text = truncate(item.text(), Math.min(remaining, MAX_EXCERPT_BYTES));
                if (text.isEmpty()) continue;
                int end = item.endLine();
                if (text.length() < item.text().length() && item.kind().equals("passage")) {
                    end = item.startLine() + (int) text.lines().count() - 1;
                }
                evidence.add(new Evidence(item.kind(), item.startLine(), end, text));
                remaining -= text.getBytes(StandardCharsets.UTF_8).length;
            }
            if (!evidence.isEmpty()) hits.add(new Hit(candidate.path, candidate.lexicalRank, candidate.vectorRank,
                candidate.score(), List.copyOf(evidence)));
        }
        return new Results(vector.coverage(), List.copyOf(hits), maxEvidenceBytes - remaining, maxEvidenceBytes, lexical.sourceCoverageComplete());
    }

    private static Evidence lexicalEvidence(RepositorySearch.Result file, String source) {
        for (var match : file.matches()) {
            if (match.line() > 0) return new Evidence(match.kind(), match.line(), match.endLine(), match.label());
        }
        return source.lines().findFirst().filter(line -> !line.isEmpty())
            .map(line -> new Evidence("source", 1, 1, line)).orElse(null);
    }

    private static String truncate(String text, int bytes) {
        int end = 0;
        while (end < text.length()) {
            int cp = text.codePointAt(end);
            int size = cp <= 0x7f ? 1 : cp <= 0x7ff ? 2 : cp <= 0xffff ? 3 : 4;
            if (size > bytes) break;
            bytes -= size;
            end += Character.charCount(cp);
        }
        return text.substring(0, end);
    }
}
