package dev.branchbraid.platform;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

class HybridRelevanceTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "BRANCHBRAID_EVAL_E5_MODEL", matches = ".+")
    void compareTopFileAgainstLabeledEnglishAndBulgarianQueries() throws Exception {
        var json = new ObjectMapper();
        var fixture = json.readTree(getClass().getResourceAsStream("/hybrid-relevance.json"));
        var files = fixture.get("files");
        var queries = fixture.get("queries");
        var source = new ArrayList<String>();
        var prompts = new ArrayList<String>();
        files.forEach(file -> source.add(file.get("source_excerpt").asString()));
        queries.forEach(query -> prompts.add(query.get("query").asString()));
        var encoder = new LocalEmbeddingEncoder(System.getenv("BRANCHBRAID_TEST_VECTOR_PYTHON"), "../embeddings/encode.py",
            System.getenv("BRANCHBRAID_EVAL_E5_MODEL"), json);
        var passages = encoder.encode("passage",source);
        var coverage = new SemanticRetrieval.Coverage("a".repeat(40),"polyglot-v3",passages.profile(),files.size(),false);
        int lexicalCorrect = 0, semanticCorrect = 0, hybridCorrect = 0;
        for (int i = 0; i < prompts.size(); i++) {
            var lexical = RepositorySearch.search(files,"[]","[]",prompts.get(i),"",RepositorySearch.Scope.ALL,0);
            var queryVector = encoder.encode("query", List.of(prompts.get(i))).vectors().getFirst();
            var hits = new ArrayList<SemanticRetrieval.Hit>();
            for (int j = 0; j < files.size(); j++) {
                String text = source.get(j);
                hits.add(new SemanticRetrieval.Hit(files.get(j).get("path").asString(),1,(int)text.lines().count(),text,
                    cosine(queryVector,passages.vectors().get(j))));
            }
            hits.sort(Comparator.comparingDouble(SemanticRetrieval.Hit::cosine).reversed().thenComparing(SemanticRetrieval.Hit::path));
            var hybrid = HybridRetrieval.fuse(files,lexical,new SemanticRetrieval.Results(coverage,hits),5,2048);
            String expected = queries.get(i).get("relevant").asString();
            if (!lexical.files().isEmpty() && expected.equals(lexical.files().getFirst().path())) lexicalCorrect++;
            if (expected.equals(hits.getFirst().path())) semanticCorrect++;
            if (expected.equals(hybrid.hits().getFirst().path())) hybridCorrect++;
            System.out.printf("Query %s: expected %s, hybrid %s%n", prompts.get(i),expected,hybrid.hits().getFirst().path());
        }
        System.out.printf("Model %s, Recall@1 out of %d: lexical %d, vector %d, hybrid %d%n",
            passages.profile(),prompts.size(),lexicalCorrect,semanticCorrect,hybridCorrect);
        assertEquals(7, prompts.size());
        assertTrue(lexicalCorrect >= 3);
    }

    private static double cosine(float[] a, float[] b) {
        double dot = 0, left = 0, right = 0;
        for (int i=0; i<a.length; i++) {
            dot += a[i] * b[i];
            left += a[i] * a[i];
            right += b[i] * b[i];
        }
        return dot / Math.sqrt(left * right);
    }
}
