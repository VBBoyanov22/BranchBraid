package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

class SnapshotPublicationTest {
    // Use a disposable PostgreSQL database. The test owns one randomly named schema.
    @Test
    @EnabledIfEnvironmentVariable(named = "BRANCHBRAID_TEST_DB_URL", matches = ".+")
    void migratesOldSnapshotsAndFencesConcurrentObservationsAndAttempts() {
        String url = System.getenv("BRANCHBRAID_TEST_DB_URL");
        var admin = new DriverManagerDataSource(url, System.getenv("BRANCHBRAID_TEST_DB_USER"), System.getenv("BRANCHBRAID_TEST_DB_PASSWORD"));
        String schema = "publish_" + UUID.randomUUID().toString().replace("-", "");
        var config = Flyway.configure().dataSource(admin).schemas(schema).defaultSchema(schema);
        var database = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
            System.getenv("BRANCHBRAID_TEST_DB_USER"), System.getenv("BRANCHBRAID_TEST_DB_PASSWORD"));
        var jdbc = JdbcClient.create(database);
        var connections = new RepositoryConnections(jdbc);
        var github = mock(GitHubClient.class);
        var worker = mock(SnapshotWorker.class);
        var repo = new GitHubClient.Repository(7, "example", null, "owner/example", false, "main", "public");
        String email = "owner@example.test", a = "a".repeat(40), b = "b".repeat(40), c = "c".repeat(40);
        var index = new RepositoryIndexing(jdbc, mock(AccountBilling.class), github, worker);
        try {
            config.target("8").load().migrate();
            jdbc.sql("INSERT INTO accounts(email, github_user_id, email_verified_at) VALUES (?, 42, now())").param(email).update();
            jdbc.sql("INSERT INTO repository_connections VALUES (1,7,'owner/example','main',?,false,now())").param(a).update();
            jdbc.sql("INSERT INTO repository_indexes(account_id,github_repository_id,branch,commit_sha,attempt_id,state,snapshot) VALUES (1,7,'main',?,?,'ready',CAST(? AS jsonb))")
                .params(a, UUID.randomUUID(), artifact(a, "polyglot-v2")).update();
            Flyway.configure().dataSource(admin).schemas(schema).defaultSchema(schema).load().migrate();
            when(github.repository(null, 7, "owner/example")).thenReturn(repo);

            long scan = connections.beginObservation();
            assertTrue(connections.save(email, repo, "main", b, connections.beginObservation()) > 0);
            assertEquals(0, connections.save(email, repo, "main", a, scan));
            var targetB = index.find(email, 7, "main");
            assertEquals(b, targetB.commit());
            assertEquals(a, index.readStatus(targetB).activeCommit());
            assertTrue(index.repositoryMap(email, 7, "main", a, "", 0, null, null).contains("sample.py"));

            when(worker.build(eq(repo.fullName()), eq(b), isNull(), eq(true), any(), any())).thenThrow(new SnapshotWorker.IndexingFailure("test failure"));
            assertEquals("failed", index.indexBranch(email, targetB, null).state());
            assertEquals(a, index.readStatus(targetB).activeCommit());
            assertTrue(index.repositoryMap(email, 7, "main", a, "", 0, null, null).contains("sample.py"));
            assertThrows(ResponseStatusException.class, () -> index.repositoryMap("peer@example.test", 7, "main", a, "", 0, null, null));

            doAnswer(call -> {
                assertTrue(call.getArgument(4, BooleanSupplier.class).getAsBoolean());
                connections.save(email, repo, "main", c, connections.beginObservation());
                connections.save(email, repo, "main", b, connections.beginObservation());
                return artifact(b, SnapshotWorker.PIPELINE);
            }).when(worker).build(eq(repo.fullName()), eq(b), isNull(), eq(true), any(), any());
            index.indexBranch(email, targetB, null);
            var freshB = index.find(email, 7, "main");
            assertTrue(freshB.generation() > targetB.generation());
            assertEquals(a, index.readStatus(freshB).activeCommit());
            doAnswer(call -> {
                assertTrue(call.getArgument(4, BooleanSupplier.class).getAsBoolean());
                return artifact(b, SnapshotWorker.PIPELINE);
            }).when(worker).build(eq(repo.fullName()), eq(b), isNull(), eq(true), any(), any());
            var ready = index.indexBranch(email, freshB, null);
            assertEquals("ready", ready.state());
            assertEquals(b, ready.activeCommit());
            assertTrue(index.repositoryMap(email, 7, "main", a, "", 0, null, null).contains("sample.py"));
            assertTrue(index.repositoryMap(email, 7, "main", b, "", 0, null, null).contains("sample.py"));
        } finally {
            index.stop();
            JdbcClient.create(admin).sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private static String artifact(String commit, String pipeline) {
        return """
            {"commit":"%s","pipeline":"%s","counts":{"indexed_files":1},"languages":{"python":{}},
             "files":[{"path":"sample.py","language":"python","symbols":[]}],"edges":[],"unresolved_imports":[]}
            """.formatted(commit, pipeline);
    }
}
