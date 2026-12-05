package dev.branchbraid.platform;

import java.net.CookieManager;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.verify;
import static org.junit.jupiter.api.Assertions.assertFalse;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"server.servlet.session.cookie.secure=false", "branchbraid.mcp.enabled=true"})
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="BRANCHBRAID_TEST_POSTGRES", matches="true")
class PublishedEvidenceIntegrationTest {
    private static final String COMMIT = "a".repeat(40);
    private static final String MAP = "/v1/github/repositories/123/map?branch=main&commit=" + COMMIT;
    private static final String PASSWORD = "DemoAudit-Password-42";
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired ObjectMapper json;
    @MockitoBean GitHubClient github;
    @MockitoBean SnapshotWorker worker;
    @MockitoBean SemanticRetrieval semantic;
    @Autowired RepositoryIndexing indexing;

    @Test
    void failedReplacementKeepsAuthorizedPublishedEvidence() throws Exception {
        String nonce = java.util.UUID.randomUUID().toString();
        String ownerEmail = "owner-" + nonce + "@example.test";
        String peerEmail = "peer-" + nonce + "@example.test";
        long owner = account(ownerEmail);
        account(peerEmail);
        jdbc.sql("INSERT INTO repository_connections(account_id,github_repository_id,full_name,branch,commit_sha,private_repository) VALUES (?,123,'owner/audit','main',?,false)")
            .params(owner, COMMIT).update();
        when(github.repository(null, 123, "owner/audit"))
            .thenReturn(new GitHubClient.Repository(123, "audit", null, "owner/audit", false, "main", "public"));
        when(worker.build(org.mockito.ArgumentMatchers.eq("owner/audit"), org.mockito.ArgumentMatchers.eq(COMMIT),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(true), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
            .thenAnswer(invocation -> {
                java.util.function.BooleanSupplier fetched = invocation.getArgument(4);
                assertTrue(fetched.getAsBoolean());
                java.util.function.Supplier<String> previous = invocation.getArgument(5);
                org.junit.jupiter.api.Assertions.assertNull(previous.get());
                return "{\"pipeline\":\"" + SnapshotWorker.PIPELINE + "\",\"parser_profile\":{},\"files\":[{\"path\":\"one.py\",\"language\":\"python\",\"symbols\":[]}],\"edges\":[],\"languages\":{},\"counts\":{}}";
            });
        var ownerClient = login(ownerEmail);
        var first = indexing.find(ownerEmail, 123, "main");
        assertEquals("ready", indexing.indexBranch(ownerEmail, first, null).state());
        assertTrue(get(ownerClient, MAP).body().contains("one.py"));
        jdbc.sql("UPDATE repository_connections SET commit_sha=? WHERE account_id=?").params("b".repeat(40), owner).update();
        when(worker.build(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq("b".repeat(40)),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(true), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
            .thenAnswer(invocation -> {
                java.util.function.Supplier<String> previous = invocation.getArgument(5);
                assertTrue(previous.get().contains("one.py"));
                throw new IllegalStateException("synthetic parser failure");
            });
        var next = indexing.find(ownerEmail, 123, "main");
        assertEquals("failed", indexing.indexBranch(ownerEmail, next, null).state());

        var retained = get(ownerClient, MAP);
        assertEquals(200, retained.statusCode());
        assertTrue(retained.body().contains("one.py"));
        var path = "/v1/github/repositories/123/mcp-credential?branch=main&commit=" + COMMIT;
        var issued = manage(ownerClient, "POST", path);
        assertEquals(201, issued.statusCode());
        var token = json.readTree(issued.body()).get("token").asString();
        var caller = client();
        assertEquals(401, rpc(caller, "", "tools/list", "{}").statusCode());
        assertTrue(rpc(caller, token, "initialize", """
            {"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"acceptance","version":"1"}}
            """).body().contains("serverInfo"));
        assertTrue(rpc(caller, token, "tools/list", "{}").body().contains("search_code"));
        var result = rpc(caller, token, "tools/call", """
            {"name":"search_code","arguments":{"query":"one.py"}}
            """);
        assertEquals(200, result.statusCode());
        assertTrue(result.body().contains("one.py"));
        assertTrue(result.body().contains(COMMIT));
        when(semantic.search(ownerEmail, 123, "main", COMMIT, "example", 5))
            .thenReturn(new SemanticRetrieval.Results(new SemanticRetrieval.Coverage(COMMIT, SnapshotWorker.PIPELINE,
                "test-profile", 1, false), java.util.List.of(new SemanticRetrieval.Hit("one.py", 1, 1, "example", 1.0))));
        var semanticResult = rpc(caller, token, "tools/call", """
            {"name":"semantic_search","arguments":{"query":"example"}}
            """);
        assertTrue(semanticResult.body().contains("test-profile"));
        assertTrue(semanticResult.body().contains("one.py"));
        assertEquals(204, manage(ownerClient, "DELETE", path).statusCode());
        assertEquals(401, rpc(caller, token, "tools/list", "{}").statusCode());
        assertEquals(404, get(login(peerEmail), MAP).statusCode());
        assertEquals(401, get(client(), MAP).statusCode());
    }

    @Test
    void emptyProjectPublishesOnlyTheOwnersReviewedPublicProposal() throws Exception {
        String suffix = UUID.randomUUID().toString();
        String ownerEmail = "setup-owner-" + suffix + "@example.test";
        String peerEmail = "setup-peer-" + suffix + "@example.test";
        long ownerId = account(ownerEmail);
        account(peerEmail);
        String branch = "release/approved", name = "fixture-org/bootstrap", head = "c".repeat(40);
        var repo = new GitHubClient.Repository(412, "bootstrap", null, name, false, "main", "public");
        String proposal = json.writeValueAsString(Map.of("repositoryUrl", "https://github.com/" + name,
            "branch", branch, "head", head));
        var owner = login(ownerEmail);
        var peer = login(peerEmail);
        var agent = client();
        try {
            var created = postJson(owner, "/v1/projects", "{\"name\":\"Empty project\"}");
            assertEquals(201, created.statusCode());
            var project = json.readTree(created.body());
            assertFalse(project.get("bound").asBoolean());
            var id = UUID.fromString(project.get("id").asString());
            String setup = "/v1/projects/" + id + "/setup";
            assertEquals(404, manage(peer,"POST",setup).statusCode());

            assertEquals(403, owner.send(HttpRequest.newBuilder(uri(setup))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            String expired = setupToken(owner, setup);
            jdbc.sql("UPDATE project_setup_sessions SET expires_at=now()-interval '1 second' WHERE project_id=?")
                .param(id).update();
            assertEquals(404, propose(agent, expired, proposal).statusCode());
            String revoked = setupToken(owner, setup);
            assertEquals(204, manage(owner,"DELETE",setup).statusCode());
            assertEquals(404, propose(agent, revoked, proposal).statusCode());

            String token = setupToken(owner, setup);
            assertEquals(202, propose(agent, token, proposal).statusCode());
            assertEquals(409, propose(agent, token, proposal).statusCode());
            assertEquals(404, get(peer, setup).statusCode());
            assertEquals(404, postJson(peer, setup + "/approve", proposal).statusCode());
            var review = json.readTree(get(owner, setup).body());
            assertEquals("proposed", review.get("state").asString());
            assertEquals(head, review.get("head").asString());
            assertEquals(branch, review.get("branch").asString());
            assertEquals("https://github.com/" + name, review.get("repositoryUrl").asString());
            assertEquals(0, connectionCount(ownerId));

            when(github.repositoryByName(null, name)).thenReturn(repo);
            when(github.branchCommit(null, repo, branch)).thenReturn("d".repeat(40));
            assertEquals(409, postJson(owner, setup + "/approve", proposal).statusCode());
            assertEquals(0, connectionCount(ownerId));
            assertFalse(json.readTree(get(owner, "/v1/projects").body()).get(0).get("bound").asBoolean());
            when(github.branchCommit(null, repo, branch)).thenReturn(head);
            assertEquals(409, postJson(owner, setup + "/approve", proposal.replace(head, "e".repeat(40))).statusCode());
            assertEquals(0, connectionCount(ownerId));
            when(github.repository(null, 412, name)).thenReturn(repo);
            when(worker.build(eq(name), eq(head),
                    isNull(), eq(true),
                    any(), any())).thenAnswer(call -> {
                assertTrue(call.getArgument(4, BooleanSupplier.class).getAsBoolean());
                return "{\"pipeline\":\"" + SnapshotWorker.PIPELINE + "\",\"files\":[{\"path\":\"entry.py\",\"language\":\"python\",\"symbols\":[]}],\"edges\":[],\"languages\":{},\"counts\":{}}";
            });
            assertEquals(204, postJson(owner, setup + "/approve", proposal).statusCode());
            assertEquals(204, postJson(owner, setup + "/approve", proposal).statusCode());
            assertTrue(json.readTree(get(owner, "/v1/projects").body()).get(0).get("bound").asBoolean());
            assertEquals(1, connectionCount(ownerId));
            String path = "/v1/github/repositories/412/map?branch=release%2Fapproved&commit=" + head;
            HttpResponse<String> map;
            long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
            do {
                map = get(owner, path);
                if (map.statusCode() == 200) break;
                Thread.sleep(100);
            } while (System.nanoTime() < deadline);
            assertEquals(200, map.statusCode());
            assertTrue(map.body().contains("entry.py"));
            assertEquals(404, get(peer, path).statusCode());
            verify(worker).build(eq(name),
                eq(head), isNull(), eq(true),
                any(), any());
        } finally {
            jdbc.sql("DELETE FROM accounts WHERE email IN (?,?)").params(ownerEmail, peerEmail).update();
            owner.close();
            peer.close();
            agent.close();
        }
    }

    private int connectionCount(long owner) {
        return jdbc.sql("SELECT count(*) FROM repository_connections WHERE account_id=?").param(owner).query(Integer.class).single();
    }

    private String setupToken(HttpClient owner, String setup) throws Exception {
        var invite = manage(owner, "POST", setup);
        assertEquals(201, invite.statusCode());
        return json.readTree(invite.body()).get("token").asString();
    }

    private HttpResponse<String> propose(HttpClient agent, String token, String payload) throws Exception {
        return agent.send(HttpRequest.newBuilder(uri("/v1/project-setup/proposals"))
            .header("Content-Type", "application/json").header("Authorization", "Bearer " + token)
            .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient session, String path, String payload) throws Exception {
        var csrf = json.readTree(get(session, "/v1/auth/csrf").body());
        return session.send(HttpRequest.newBuilder(uri(path)).header("Content-Type","application/json")
            .header(csrf.get("headerName").asString(), csrf.get("token").asString())
            .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> manage(HttpClient session, String method, String path) throws Exception {
        var csrf = json.readTree(get(session, "/v1/auth/csrf").body());
        var request = HttpRequest.newBuilder(uri(path))
            .header(csrf.get("headerName").asString(), csrf.get("token").asString())
            .method(method, HttpRequest.BodyPublishers.noBody()).build();
        return session.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> rpc(HttpClient client, String token, String method, String params) throws Exception {
        var message = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}";
        var builder = HttpRequest.newBuilder(uri("/mcp")).header("Content-Type","application/json")
            .header("Accept","application/json, text/event-stream");
        if (!token.isEmpty()) builder.header("Authorization","Bearer " + token);
        return client.send(builder.POST(HttpRequest.BodyPublishers.ofString(message)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private long account(String email) {
        return jdbc.sql("INSERT INTO accounts(email,password_hash,email_verified_at) VALUES (?,?,now()) RETURNING id")
            .params(email, passwords.encode(PASSWORD)).query(Long.class).single();
    }

    private HttpClient login(String email) throws Exception {
        var client = client();
        var csrf = json.readTree(get(client, "/v1/auth/csrf").body());
        var request = HttpRequest.newBuilder(uri("/v1/auth/login"))
            .header(csrf.get("headerName").asString(), csrf.get("token").asString())
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("email=" + email + "&password=" + PASSWORD)).build();
        assertEquals(204, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
        return client;
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private HttpClient client() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
