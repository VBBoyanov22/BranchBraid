package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class SemanticRetrievalTest {
    @Test
    void passageBudgetGivesLaterFilesAnOpportunity() {
        var result = SemanticRetrieval.collectPassages(new SemanticRetrieval.FileExcerpt[]{
            new SemanticRetrieval.FileExcerpt("a.java", "x\n".repeat(12 * 256), false),
            new SemanticRetrieval.FileExcerpt("z.java", "return 42;", false)
        });
        assertTrue(result.partial());
        assertEquals(256, result.passages().size());
        assertEquals("z.java", result.passages().get(1).path());
        assertEquals(1, result.passages().get(1).startLine());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BRANCHBRAID_TEST_VECTOR_MODEL", matches = ".+")
    void indexesLocalModelAndRanksWithinThePublishedPublicSnapshotAndProfile() throws Exception {
        String url = System.getenv("BRANCHBRAID_TEST_DB_URL"), user = System.getenv("BRANCHBRAID_TEST_DB_USER");
        var admin = new DriverManagerDataSource(url, user, System.getenv("BRANCHBRAID_TEST_DB_PASSWORD"));
        String schema = "semantic_" + UUID.randomUUID().toString().replace("-", "");
        var db = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
            user, System.getenv("BRANCHBRAID_TEST_DB_PASSWORD"));
        var jdbc = JdbcClient.create(db);
        var github = mock(GitHubClient.class);
        var index = new RepositoryIndexing(jdbc, mock(AccountBilling.class), github, mock(SnapshotWorker.class));
        var json = new ObjectMapper();
        Path fixture = Path.of(System.getenv("BRANCHBRAID_TEST_VECTOR_MODEL")), model = Files.createTempDirectory("bb-model-fixture-");
        String email = "owner@example.test", commit = "a".repeat(40);
        LocalEmbeddingEncoder encoder = null;
        try {
            for (String file : new String[]{"model.onnx", "tokenizer.json"}) Files.copy(fixture.resolve(file), model.resolve(file));
            Flyway.configure().dataSource(admin).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/semantic").load().migrate();
            jdbc.sql("INSERT INTO accounts(email, github_user_id, email_verified_at) VALUES (?, 10, now())").param(email).update();
            jdbc.sql("INSERT INTO repository_connections(account_id, github_repository_id, full_name, branch, commit_sha, private_repository) VALUES (1,9,'owner/sample','main',?,false)").param(commit).update();
            jdbc.sql("""
                INSERT INTO repository_published_snapshots(account_id, github_repository_id, branch, commit_sha, pipeline, private_repository, snapshot)
                VALUES (1,9,'main',?,'polyglot-v3',false,CAST(? AS jsonb))
                """).params(commit,"""
                {"files":[{"path":"first.py","language":"python","symbols":[],"source_excerpt":"alpha"},{"path":"second.py","language":"python","symbols":[],"source_excerpt":"beta","source_excerpt_truncated":true}]}
                """).update();
            when(github.repository(null,9,"owner/sample")).thenReturn(new GitHubClient.Repository(9,"sample",null,"owner/sample",false,"main","public"));
            encoder = new LocalEmbeddingEncoder(System.getenv("BRANCHBRAID_TEST_VECTOR_PYTHON"), "../embeddings/encode.py", model.toString(), json);
            var service = new SemanticRetrieval(index, github, encoder, jdbc, new TransactionTemplate(new DataSourceTransactionManager(db)), json);
            jdbc.sql("UPDATE repository_connections SET active_commit_sha=?,active_pipeline='polyglot-v3' WHERE account_id=1 AND github_repository_id=9")
                .param(commit).update();
            // A different parser has also published this exact Git tree. The binding still serves v3.
            jdbc.sql("""
                INSERT INTO repository_published_snapshots(account_id,github_repository_id,branch,commit_sha,pipeline,private_repository,snapshot)
                VALUES (1,9,'main',?,?,false,CAST(? AS jsonb))
                """).params(commit, SnapshotWorker.PIPELINE, """
                {"files":[{"path":"new.py","language":"python","symbols":[],"source_excerpt":"alpha"}]}
                """).update();
            var backfill = new SemanticBackfill(jdbc, encoder, service);
            backfill.indexNext();
            assertEquals(1, jdbc.sql("SELECT count(*) FROM semantic_snapshot_profiles").query(Integer.class).single());
            assertEquals(0, jdbc.sql("SELECT count(*) FROM semantic_backfill_attempts").query(Integer.class).single());
            backfill.indexNext();
            assertEquals(1, jdbc.sql("SELECT count(*) FROM semantic_snapshot_profiles").query(Integer.class).single());
            var coverage = service.build(email,9,"main",commit);
            assertEquals("polyglot-v3", coverage.pipeline());
            assertEquals("polyglot-v3", jdbc.sql("SELECT pipeline FROM semantic_snapshot_profiles").query(String.class).single());
            assertEquals(coverage.modelProfile(), encoder.profileId());
            assertEquals("second.py", index.search(email,9,"main",commit,"beta","",RepositorySearch.Scope.ALL,0,null)
                .files().getFirst().path());
            assertEquals(2,coverage.passages());
            assertTrue(coverage.partial());
            assertEquals(coverage,service.build(email,9,"main",commit));
            var result = service.search(email,9,"main",commit,"beta",2);
            assertEquals(coverage,result.coverage());
            assertEquals("second.py",result.hits().getFirst().path());
            assertEquals(1.0,result.hits().getFirst().cosine(),1e-6);
            assertEquals(0.0,result.hits().getLast().cosine(),1e-6);
            assertEquals(1,result.hits().getFirst().startLine());
            assertEquals(404,assertThrows(ResponseStatusException.class,
                () -> service.search("other@example.test",9,"main",commit,"beta",2)).getStatusCode().value());
            assertEquals(409,assertThrows(ResponseStatusException.class,
                () -> service.search(email,9,"main","b".repeat(40),"beta",2)).getStatusCode().value());
            var hybrid = service.hybridSearch(email,9,"main",commit,"beta",2,128);
            var first = hybrid.hits().getFirst();
            assertEquals(coverage, hybrid.coverage());
            assertEquals("second.py", first.path());
            assertEquals(1, first.lexicalRank());
            assertEquals(1, first.vectorRank());
            assertEquals(1, first.evidence().getFirst().startLine());
            assertEquals("beta", first.evidence().getFirst().text());
            assertEquals(404,assertThrows(ResponseStatusException.class,
                () -> service.hybridSearch("other@example.test",9,"main",commit,"beta",2,128)).getStatusCode().value());
            assertEquals(409,assertThrows(ResponseStatusException.class,
                () -> service.hybridSearch(email,9,"main","b".repeat(40),"beta",2,128)).getStatusCode().value());
            jdbc.sql("UPDATE repository_connections SET active_pipeline=?").param(SnapshotWorker.PIPELINE).update();
            var expired = UUID.randomUUID();
            jdbc.sql("""
                INSERT INTO semantic_backfill_attempts(account_id,github_repository_id,branch,commit_sha,pipeline,model_profile,claim_id,retry_after)
                VALUES (1,9,'main',?,?,?,?,now()-interval '1 second')
                """).params(commit, SnapshotWorker.PIPELINE, SemanticRetrieval.storageProfile(coverage.modelProfile()), expired).update();
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.buildClaim(
                new SemanticBackfill.Job(email,9,"main",commit,SnapshotWorker.PIPELINE,coverage.modelProfile(),expired))).getStatusCode().value());
            var changedModel = new SemanticBackfill.Job(email,9,"main",commit,SnapshotWorker.PIPELINE,"changed-model",expired);
            assertEquals("The claimed embedding profile changed",
                assertThrows(ResponseStatusException.class, () -> service.buildClaim(changedModel)).getReason());
            assertEquals(1, jdbc.sql("SELECT count(*) FROM semantic_snapshot_profiles").query(Integer.class).single());
            backfill.indexNext();
            assertEquals(SnapshotWorker.PIPELINE, service.search(email,9,"main",commit,"alpha",2).coverage().pipeline());
            assertEquals("new.py", service.search(email,9,"main",commit,"alpha",2).hits().getFirst().path());
            assertEquals(0, jdbc.sql("SELECT count(*) FROM semantic_backfill_attempts").query(Integer.class).single());

            Files.writeString(model.resolve("profile-change.txt"),"fixture revision two");
            assertEquals(409,assertThrows(ResponseStatusException.class,
                () -> service.search(email,9,"main",commit,"beta",2)).getStatusCode().value());
            when(github.repository(null, 9, "owner/sample")).thenReturn(new GitHubClient.Repository(9, "sample", null,
                "owner/sample", true, "main", "private"));
            assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.hybridSearch(email,9,"main",commit,"beta",2,128)).getStatusCode().value());
            assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.search(email, 9, "main", commit, "beta", 2)).getStatusCode().value());
        } finally {
            if (encoder != null) encoder.close();
            index.stop();
            JdbcClient.create(admin).sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
            for (String file : new String[]{"model.onnx", "tokenizer.json", "profile-change.txt"}) Files.deleteIfExists(model.resolve(file));
            Files.deleteIfExists(model);
        }
    }
}
