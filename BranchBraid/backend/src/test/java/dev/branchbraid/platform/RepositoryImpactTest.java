package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class RepositoryImpactTest {
    @Test
    void tracesShortestPerFilePathsWithEvidenceAndBoundsDepthEvenWithCycles() {
        var report = RepositoryImpact.analyze(graph(
            edge("api/handlers.py", "auth/session.py", 8),
            edge("api/handlers.py", "auth/session.py", 3),
            edge("web/app.py", "api/handlers.py", 11),
            edge("web/app.py", "auth/session.py", 19),
            edge("tests/test_session.py", "web/app.py", 7),
            edge("tools/ci.py", "tests/test_session.py", 1),
            edge("tools/wrapper.py", "tools/ci.py", 2),
            edge("auth/session.py", "web/app.py", 23)), "auth/session.py");

        assertEquals(2, report.direct());
        assertEquals(2, report.indirect());
        assertEquals(1, report.tests());
        assertEquals(List.of("api/handlers.py", "web/app.py", "tests/test_session.py", "tools/ci.py"),
            report.traces().stream().map(RepositoryImpact.Trace::path).toList());
        assertEquals(3, report.traces().getFirst().steps().getFirst().line());
        var test = report.traces().get(2);
        assertTrue(test.test());
        assertEquals(List.of("web/app.py", "auth/session.py"),
            test.steps().stream().map(RepositoryImpact.Step::target).toList());
    }

    @Test
    void choosesAUsefulDefaultAndKeepsTestsVisibleBeyondTheResultLimit() {
        var edges = IntStream.range(0, 60).mapToObj(index -> edge("app/" + index + ".py", "lib/core.py", 6))
            .collect(Collectors.toCollection(java.util.ArrayList::new));
        edges.add(edge("tests/test_core.py", "lib/core.py", 7));
        var report = RepositoryImpact.analyze(graph(edges.toArray(String[]::new)), null);

        assertEquals("lib/core.py", report.file());
        assertEquals(List.of(new RepositoryImpact.Suggestion("lib/core.py", 61)), report.suggestions());
        assertEquals(61, report.direct());
        assertEquals(50, report.traces().size());
        assertEquals("tests/test_core.py", report.traces().getLast().path());
        assertEquals(0, RepositoryImpact.analyze("[]", "README.md").direct());
    }

    private static String graph(String... edges) {
        return "[" + String.join(",", edges) + "]";
    }

    private static String edge(String source, String target, int line) {
        return """
            {"source":"%s","target":"%s","import":"example","span":{"start_line":%d}}
            """.formatted(source, target, line);
    }
}
