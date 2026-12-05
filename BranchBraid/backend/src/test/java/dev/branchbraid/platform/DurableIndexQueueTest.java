package dev.branchbraid.platform;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "BRANCHBRAID_TEST_DB_URL", matches = ".+")
class DurableIndexQueueTest {
    @Test
    void queuedPublicWorkSurvivesRestartAndInlineUsesTheSameSlot() throws Exception {
        String url = System.getenv("BRANCHBRAID_TEST_DB_URL");
        var admin = new DriverManagerDataSource(url, System.getenv("BRANCHBRAID_TEST_DB_USER"), System.getenv("BRANCHBRAID_TEST_DB_PASSWORD"));
        String schema = "queue_" + UUID.randomUUID().toString().replace("-", "");
        var db = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
            admin.getUsername(), admin.getPassword());
        var jdbc = JdbcClient.create(db);
        var github = mock(GitHubClient.class);
        var worker = mock(SnapshotWorker.class);
        var billing = mock(AccountBilling.class);
        var old = new RepositoryIndexing(jdbc, billing, github, worker);
        var service = new RepositoryIndexing(jdbc, billing, github, worker);
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var current = new AtomicInteger();
        var peak = new AtomicInteger();
        var threads = Executors.newFixedThreadPool(2);
        String email = "queue@example.test", a = "a".repeat(40), b = "b".repeat(40);
        try {
            Flyway.configure().dataSource(admin).schemas(schema).defaultSchema(schema).load().migrate();
            jdbc.sql("INSERT INTO accounts(email, github_user_id, email_verified_at) VALUES (?, 42, now())").param(email).update();
            var connections = new RepositoryConnections(jdbc);
            var repo = new GitHubClient.Repository(7, "demo", null, "example/demo", false, "main", "public");
            when(github.repository(null, 7, "example/demo")).thenReturn(repo);
            connections.save(email, repo, "main", a, connections.beginObservation());
            connections.save(email, repo, "second", b, connections.beginObservation());
            assertEquals("queued", old.start(email, 7, "main", null).state());
            jdbc.sql("UPDATE repository_indexes SET pipeline='polyglot-v3' WHERE branch='main'").update();
            assertEquals("queued", service.readStatus(service.find(email, 7, "main")).state());
            old.stop();
            when(worker.build(anyString(), anyString(), isNull(), eq(true), any(), any())).thenAnswer(call -> {
                peak.accumulateAndGet(current.incrementAndGet(), Math::max);
                try {
                    assertTrue(call.getArgument(4, BooleanSupplier.class).getAsBoolean());
                    if (a.equals(call.getArgument(1))) {
                        running.countDown();
                        assertTrue(release.await(8, TimeUnit.SECONDS));
                    }
                    return artifact("initial");
                } finally {
                    current.decrementAndGet();
                }
            });
            var first = threads.submit(service::pollPublic);
            assertTrue(running.await(8, TimeUnit.SECONDS));
            assertEquals("queued", service.start(email, 7, "second", null).state());
            service.pollPublic();
            var targetB = service.find(email, 7, "second");
            assertEquals("queued", service.readStatus(targetB).state());
            var second = threads.submit(() -> service.indexBranch(email, targetB, null));
            release.countDown();
            first.get(8, TimeUnit.SECONDS);
            assertEquals("ready", second.get(8, TimeUnit.SECONDS).state());
            assertEquals(1, peak.get());

            // A rolling upgrade leaves a live older binary's lease alone. Once expired, adopt the work.
            var oldAttempt = UUID.randomUUID();
            jdbc.sql("UPDATE repository_indexes SET state='fetching',pipeline='polyglot-v2',attempt_id=?,lease_until=now()+interval '1 minute' WHERE branch='main'")
                .param(oldAttempt).update();
            service.pollPublic();
            assertEquals(oldAttempt, jdbc.sql("SELECT attempt_id FROM repository_indexes WHERE branch='main'").query(UUID.class).single());
            jdbc.sql("UPDATE repository_indexes SET lease_until=now()-interval '1 minute' WHERE branch='main'").update();
            var newer = "c".repeat(40);
            connections.save(email, repo, "third", newer, connections.beginObservation());
            service.start(email, 7, "third", null);
            // Old in-flight attempts cannot publish after expiry. A new process can take over.
            var replacement = new RepositoryIndexing(jdbc, billing, github, worker);
            try {
                doAnswer(call -> {
                    assertTrue(call.getArgument(4, BooleanSupplier.class).getAsBoolean());
                    jdbc.sql("UPDATE repository_indexes SET lease_until=now()-interval '1 second' WHERE branch='third'").update();
                    return artifact("expired-attempt");
                }).when(worker).build(anyString(),eq(newer),isNull(),eq(true),any(),any());
                service.pollPublic();
                assertEquals(SnapshotWorker.PIPELINE, jdbc.sql("SELECT pipeline FROM repository_indexes WHERE branch='main'").query(String.class).single());
                assertNotEquals(oldAttempt, jdbc.sql("SELECT attempt_id FROM repository_indexes WHERE branch='main'").query(UUID.class).single());
                service.pollPublic();
                assertNull(service.readStatus(service.find(email, 7, "third")).activeCommit());
                doAnswer(call -> {
                    assertTrue(call.getArgument(4, BooleanSupplier.class).getAsBoolean());
                    return artifact("recovered");
                }).when(worker).build(anyString(),eq(newer),isNull(),eq(true),any(),any());
                replacement.pollPublic();
                assertEquals(newer, replacement.readStatus(replacement.find(email, 7, "third")).activeCommit());
                assertEquals("recovered", jdbc.sql("SELECT snapshot->>'marker' FROM repository_published_snapshots WHERE branch='third'").query(String.class).single());

                var privateRepo = new GitHubClient.Repository(8, "internal", null, "example/internal", true, "main", "private");
                connections.save(email, privateRepo, "private", newer, connections.beginObservation());
                when(billing.privateAccess(email)).thenReturn(true);
                jdbc.sql("""
                    INSERT INTO repository_indexes(account_id, github_repository_id, branch, commit_sha, attempt_id,
                        state, desired_generation, pipeline, lease_until)
                    SELECT account_id, github_repository_id, branch, commit_sha, ?, 'queued', desired_generation, ?, now() - interval '1 minute'
                    FROM repository_connections WHERE github_repository_id=8
                    """).params(UUID.randomUUID(), SnapshotWorker.PIPELINE).update();
                replacement.pollPublic();
                assertEquals("failed", replacement.readStatus(replacement.find(email, 8, "private")).state());
                var noSession = replacement.status(email, 8, "private", null);
                assertEquals("reauthorize", noSession.state());
                assertNull(noSession.commit());
                assertNull(noSession.activeCommit());
                var access = new GitHubClient.Access(42, "fixture", "fixture", Instant.now().plusSeconds(120));
                when(github.repository(access, 8, "example/internal")).thenReturn(privateRepo);
                assertEquals(newer, replacement.status(email, 8, "private", access).commit());
                var forbidden = new ResponseStatusException(HttpStatus.FORBIDDEN);
                when(github.repository(access, 8, "example/internal")).thenThrow(forbidden);
                assertThrows(ResponseStatusException.class, () -> replacement.status(email, 8, "private", access));
                assertThrows(ResponseStatusException.class, () -> replacement.start(email, 8, "private", access));
                var scans = new RepositoryBranchIndexing(replacement, connections, github, billing);
                try {
                    assertEquals("reauthorize", scans.status(email, 8, "private", null).state());
                    assertThrows(ResponseStatusException.class, () -> scans.status(email, 8, "private", access));
                    assertThrows(ResponseStatusException.class, () -> scans.start(email, 8, "private", access));
                } finally {
                    scans.stop();
                }
                verify(worker, never()).build(eq("example/internal"), anyString(), any(), anyBoolean(), any(), any());
            } finally {
                replacement.stop();
            }
        } finally {
            release.countDown();
            threads.shutdownNow();
            old.stop();
            service.stop();
            JdbcClient.create(admin).sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private static String artifact(String marker) {
        return "{\"pipeline\":\"" + SnapshotWorker.PIPELINE + "\",\"counts\":{},\"languages\":{},\"marker\":\"" + marker + "\"}";
    }
}
