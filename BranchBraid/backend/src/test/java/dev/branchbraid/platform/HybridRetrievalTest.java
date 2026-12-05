package dev.branchbraid.platform;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

class HybridRetrievalTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SemanticRetrieval.Coverage COVERAGE = new SemanticRetrieval.Coverage(
        "a".repeat(40), "polyglot-v3", "fixture-profile", 4, false);

    @Test
    void agreementBeatsSingleChannelAndDuplicatePassagesHaveOneVote() {
        var lex = new RepositorySearch.Results(List.of(file("a"),file("b")), 2, List.of("python"), true);
        var vec = new SemanticRetrieval.Results(COVERAGE, List.of(passage("c","first"),passage("c","second"),passage("b","b")));
        var result = HybridRetrieval.fuse(JSON.readTree("[]"), lex, vec, 10, 1024);
        assertEquals(List.of("b","a","c"), result.hits().stream().map(HybridRetrieval.Hit::path).toList());
        var best = result.hits().getFirst();
        assertEquals(2, best.lexicalRank());
        assertEquals(2, best.vectorRank());
        assertEquals(2.0/62, best.score(), 1e-12);
        assertEquals(1, best.evidence().size());
        assertNull(result.hits().get(1).vectorRank());
        assertNull(result.hits().get(2).lexicalRank());
        assertEquals(result, HybridRetrieval.fuse(JSON.readTree("[]"),lex,vec,10,1024));
    }

    @Test
    void truncationHonorsUtf8BudgetAndReturnedLineRange() {
        var lex = new RepositorySearch.Results(List.of(), 0, List.of(), false);
        var vec = new SemanticRetrieval.Results(COVERAGE, List.of(
            new SemanticRetrieval.Hit("a",10,12,"abc\nж" + "🙂".repeat(20) + "\nlast",.9)));
        var result = HybridRetrieval.fuse(JSON.readTree("[]"),lex,vec,1,65);
        var e = result.hits().getFirst().evidence().getFirst();
        assertEquals(10, e.startLine());
        assertEquals(11, e.endLine());
        assertTrue(e.text().endsWith("🙂"));
        assertTrue(result.evidenceBytes() <= 65);
        assertEquals(e.text().getBytes(StandardCharsets.UTF_8).length, result.evidenceBytes());
    }

    private static RepositorySearch.Result file(String path) {
        return new RepositorySearch.Result(path,"python",List.of(new RepositorySearch.Match("source",path,1,1,null)),1);
    }

    private static SemanticRetrieval.Hit passage(String path, String content) {
        return new SemanticRetrieval.Hit(path,1,1,content,.8);
    }
}
