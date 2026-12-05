package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class RepositorySearchTest {
    @Test
    void sourceOnlyLiteralReturnsExactLineFromStoredPrefix() {
        String files = """
            [{"path":"test.py","language":"python","symbols":[],
              "source_excerpt":"def run():\\r\\n    return 'token expired'","source_excerpt_truncated":true}]
            """;
        var hits = search(files, "[]", "[]", "token expired", "", RepositorySearch.Scope.ALL, 0);
        var match = hits.files().getFirst().matches().getFirst();
        assertEquals(new RepositorySearch.Match("source", "    return 'token expired'", 2, 2, null), match);
        assertEquals(false, hits.sourceCoverageComplete());
        assertEquals(0, search(files, "[]", "[]", "outside", "", RepositorySearch.Scope.SOURCE, 0).total());
    }

    @Test
    void exactDefinitionsBeatAlphabeticalPathMatchesAndIncludeLocationsBeyondThePreviewLimit() {
        var prefix = IntStream.range(1, 100).mapToObj(index -> symbol("noop" + index, index))
            .collect(Collectors.joining(","));
        String files = "[" + file("a/validate-session-notes.ts", "typescript", "")
            + "," + file("src/auth.ts", "typescript", prefix + "," + symbol("Auth.validateSession", 120)) + "]";

        var results = search(files, "[]", null, "validate session", "", RepositorySearch.Scope.ALL, 0);

        assertEquals(List.of("src/auth.ts", "a/validate-session-notes.ts"),
            results.files().stream().map(RepositorySearch.Result::path).toList());
        assertEquals(new RepositorySearch.Match("definition", "Auth.validateSession", 120, 121, "method"),
            results.files().getFirst().matches().getFirst());
    }

    @Test
    void toleratesASingleTypoWithoutPuttingItAheadOfAnExactMatch() {
        String files = "[" + file("a/validation.ts", "typescript", symbol("validateSession", 7)) + ","
            + file("b/validation.ts", "typescript", symbol("validateSessoin", 12)) + "]";
        var results = search(files, "[]", "[]", "validateSessoin", "", RepositorySearch.Scope.DEFINITIONS, 0);
        assertEquals(List.of("b/validation.ts", "a/validation.ts"),
            results.files().stream().map(RepositorySearch.Result::path).toList());
        assertEquals(0, search(files, "[]", "[]", "val", "", RepositorySearch.Scope.IMPORTS, 0).total());
    }

    @Test
    void importSearchFindsReferencesWithoutMistakingUnresolvedImportsForLocalEdges() {
        String files = "[" + file("src/app.ts", "typescript", "") + "," + file("api/routes.py", "python", "") + "]";
        String resolved = """
            [{"source":"src/app.ts","target":"auth/session.ts","import":"./session","span":{"start_line":6,"end_line":6}}]
            """;
        String unresolved = """
            [{"source":"api/routes.py","import":"external.session","span":{"start_line":17,"end_line":18}}]
            """;

        var results = search(files, resolved, unresolved, "session", "", RepositorySearch.Scope.IMPORTS, 0);
        assertEquals(2, results.total());
        assertTrue(results.files().stream().flatMap(file -> file.matches().stream())
            .anyMatch(match -> match.kind().equals("import") && "auth/session.ts".equals(match.detail())));
        var filtered = search(files, resolved, unresolved, "session", "python", RepositorySearch.Scope.IMPORTS, 0);
        assertEquals(1, filtered.total());
        assertEquals(new RepositorySearch.Match("unresolved", "external.session", 17, 18, null),
            filtered.files().getFirst().matches().getFirst());
        assertEquals(List.of("python", "typescript"), filtered.languages());
        assertEquals(0, search(files, resolved, unresolved, "session", "", RepositorySearch.Scope.DEFINITIONS, 0).total());
    }

    @Test
    void ranksMatchesBeforePagingAndKeepsOldSnapshotsSearchable() {
        String files = IntStream.range(0, 25).mapToObj(index -> file("pkg/file" + index + ".py", "python", ""))
            .collect(Collectors.joining(",", "[", "]"));
        var first = search(files, null, null, "file", "", RepositorySearch.Scope.FILES, 0);
        var second = search(files, null, null, "file", "", RepositorySearch.Scope.FILES, 20);

        assertEquals(25, first.total());
        assertEquals(20, first.files().size());
        assertEquals(5, second.files().size());
        assertTrue(first.files().stream().noneMatch(second.files()::contains));
        assertEquals(List.of("python"), search(files, null, null, "", "", RepositorySearch.Scope.ALL, 0).languages());
    }

    private static RepositorySearch.Results search(String files, String resolved, String unresolved, String query,
            String language, RepositorySearch.Scope scope, int offset) {
        return RepositorySearch.search(files, resolved, unresolved, query, language, scope, offset);
    }

    private static String file(String path, String language, String symbols) {
        return """
            {"path":"%s","language":"%s","symbols":[%s]}
            """.formatted(path, language, symbols);
    }

    private static String symbol(String name, int line) {
        return """
            {"qualified_name":"%s","kind":"method","span":{"start_line":%d,"end_line":%d}}
            """.formatted(name, line, line + 1);
    }
}
