package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@EnabledIfEnvironmentVariable(named = "BRANCHBRAID_TEST_DB_URL", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"branchbraid.mcp.enabled=true", "server.servlet.session.cookie.secure=false"})
class McpHttpTest {
    private static final String COMMIT = "a".repeat(40);
    private static final String PASSWORD = "Disposable-Mcp-Password-42";
    private static final String CREDENTIAL = "/v1/github/repositories/123/mcp-credential?branch=main";
    private static final String INITIALIZE = """
        {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",
          "capabilities":{},"clientInfo":{"name":"fixture","version":"1"}}}
        """;
    private static final String LIST = """
        {"jsonrpc":"2.0","id":"list","method":"tools/list"}
        """;
    private static final String SEARCH = """
        {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"search_code","arguments":{"query":"readState"}}}
        """;

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired ObjectMapper json;
    @MockitoBean GitHubClient github;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("BRANCHBRAID_TEST_DB_URL"));
        registry.add("spring.datasource.username", () -> System.getenv("BRANCHBRAID_TEST_DB_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("BRANCHBRAID_TEST_DB_PASSWORD", ""));
    }

    @Test
    void anonymousClientsCanReadOnlyTheTwoFixedHelperAttachments() throws Exception {
        try (var anonymous = client()) {
            assertEquals(200, send(anonymous, request(HelperDownloads.PROJECT_PATH).GET().build()).statusCode());
            assertEquals(200, send(anonymous, request(HelperDownloads.MCP_PATH).GET().build()).statusCode());
            assertEquals(200, send(anonymous, request(HelperDownloads.PROJECT_PATH)
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build()).statusCode());
            assertEquals(401, send(anonymous, request("/v1/project-setup/helpers/other.py").GET().build()).statusCode());
            assertEquals(403, send(anonymous, request(HelperDownloads.PROJECT_PATH)
                .POST(HttpRequest.BodyPublishers.noBody()).build()).statusCode());
        }
    }

    @Test
    void bearerIsScopedToReadyPublicIndexAndCanBeRotatedExpiredAndRevoked() throws Exception {
        String suffix = UUID.randomUUID().toString();
        String owner = "owner-" + suffix + "@example.test";
        String peer = "peer-" + suffix + "@example.test";
        long ownerId = account(owner);
        account(peer);
        saveSnapshot(ownerId, 123, "main", false);
        saveSnapshot(ownerId, 124, "main", true);
        when(github.repository(null, 123, "example/mcp"))
            .thenReturn(new GitHubClient.Repository(123, "mcp", null, "example/mcp", false, "main", "public"));

        try (var anonymous = client(); var ownerClient = login(owner); var peerClient = login(peer)) {
            assertEquals(401, rpc(anonymous, null, null, INITIALIZE).statusCode());
            assertEquals(401, rpc(ownerClient, null, null, INITIALIZE).statusCode());
            assertEquals(403, send(ownerClient, request(CREDENTIAL + "&commit=" + COMMIT)
                .POST(HttpRequest.BodyPublishers.noBody()).build()).statusCode());
            assertEquals(404, issue(peerClient, CREDENTIAL).statusCode());
            assertEquals(404, issue(ownerClient, CREDENTIAL.replace("123", "124")).statusCode());
            assertEquals(404, issue(ownerClient, CREDENTIAL.replace("main", "missing")).statusCode());

            var minted = issue(ownerClient, CREDENTIAL);
            assertEquals(201, minted.statusCode());
            assertEquals("no-store", minted.headers().firstValue("Cache-Control").orElseThrow());
            String token = json.readTree(minted.body()).path("token").asString();
            assertTrue(token.matches("bbm_[A-Za-z0-9_-]{43}"));
            String stored = jdbc.sql("SELECT token_digest FROM mcp_credentials WHERE account_id = ?")
                .param(ownerId).query(String.class).single();
            assertTrue(stored.matches("[0-9a-f]{64}") && !stored.equals(token));

            assertEquals(403, rpc(anonymous, token, "https://other.example", INITIALIZE).statusCode());
            assertEquals(403, rpc(anonymous, token, "null", INITIALIZE).statusCode());
            var initialized = rpc(anonymous, token, "http://127.0.0.1:5173", INITIALIZE);
            assertEquals(200, initialized.statusCode());
            assertEquals("2025-11-25", json.readTree(initialized.body()).path("result").path("protocolVersion").asString());
            assertEquals(202, rpc(anonymous, token, null,
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}").statusCode());
            assertEquals(405, send(anonymous, request("/mcp").header("Authorization", "Bearer " + token)
                .GET().build()).statusCode());
            var listing = json.readTree(rpc(anonymous, token, null, LIST).body());
            assertEquals("list", listing.path("id").asString());
            assertEquals("search_code", listing.path("result").path("tools").get(0).path("name").asString());
            var search = json.readTree(rpc(anonymous, token, null, SEARCH).body()).path("result").path("structuredContent");
            assertTrue(search.path("sourceCoverageComplete").isBoolean());
            assertFalse(search.path("sourceCoverageComplete").asBoolean());
            assertEquals("example/mcp", search.path("repository").asString());
            assertEquals("main", search.path("branch").asString());
            assertEquals(COMMIT, search.path("commit").asString());
            assertEquals("https://github.com/example/mcp/blob/" + COMMIT + "/src/state%20space.py#L4-L6",
                search.path("files").get(0).path("matches").get(0).path("url").asString());
            jdbc.sql("""
                    UPDATE repository_connections SET commit_sha = ?, desired_generation = desired_generation + 1
                    WHERE account_id = ? AND github_repository_id = 123 AND branch = 'main'
                    """).params("b".repeat(40), ownerId).update();
            var oldPin = json.readTree(rpc(anonymous, token, null, SEARCH).body()).path("result").path("structuredContent");
            assertEquals(COMMIT, oldPin.path("commit").asString());
            var override = rpc(anonymous, token, null, SEARCH.replace("\"readState\"", "\"readState\",\"repositoryId\":124"));
            assertEquals(-32602, json.readTree(override.body()).path("error").path("code").asInt());
            verify(github, times(2)).repository(null, 123, "example/mcp");

            assertEquals(204, revoke(peerClient).statusCode());
            assertEquals(200, rpc(anonymous, token, null, LIST).statusCode());
            String rotated = json.readTree(issue(ownerClient, CREDENTIAL).body()).path("token").asString();
            assertEquals(401, rpc(anonymous, token, null, LIST).statusCode());
            jdbc.sql("UPDATE mcp_credentials SET expires_at = now() WHERE account_id = ?").param(ownerId).update();
            assertEquals(401, rpc(anonymous, rotated, null, LIST).statusCode());
            String renewed = json.readTree(issue(ownerClient, CREDENTIAL).body()).path("token").asString();
            assertEquals(200, rpc(anonymous, renewed, null, LIST).statusCode());
            assertEquals(204, revoke(ownerClient).statusCode());
            assertEquals(401, rpc(anonymous, renewed, null, LIST).statusCode());
        } finally {
            jdbc.sql("DELETE FROM accounts WHERE email IN (?, ?)").params(owner, peer).update();
        }
    }

    @Test
    void setupReviewRequiresOriginalSessionAndIssuesCredentialOnlyOnOneCsrfProtectedConfirmation() throws Exception {
        String owner = "setup-" + UUID.randomUUID() + "@example.test";
        long ownerId = account(owner);
        saveSnapshot(ownerId, 123, "main", false);
        try (var anonymous = client(); var ownerClient = login(owner); var otherSession = login(owner)) {
            var start = issue(ownerClient, CREDENTIAL.replace("mcp-credential", "mcp-setup"));
            assertEquals(201, start.statusCode());
            assertFalse(start.body().contains("bbm_"));
            String path = json.readTree(start.body()).path("path").asString();
            assertTrue(path.matches("/v1/github/mcp-setup/[a-f0-9-]{36}"));
            assertEquals(401, send(anonymous, request(path).GET().build()).statusCode());
            assertEquals(404, send(otherSession, request(path).GET().build()).statusCode());
            var review = send(ownerClient, request(path).GET().build());
            assertEquals(200, review.statusCode());
            assertEquals("no-store", review.headers().firstValue("Cache-Control").orElseThrow());
            assertTrue(review.body().contains(COMMIT) && review.body().contains("example/mcp"));
            assertFalse(review.body().contains("bbm_"));
            assertEquals(403, send(ownerClient, request(path).POST(HttpRequest.BodyPublishers.noBody()).build()).statusCode());
            var csrf = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(review.body());
            assertTrue(csrf.find());
            var form = HttpRequest.BodyPublishers.ofString("_csrf=" + csrf.group(1));
            var confirm = request(path).header("Content-Type", "application/x-www-form-urlencoded").POST(form).build();
            var approved = send(ownerClient, confirm);
            assertEquals(200, approved.statusCode());
            var bearer = Pattern.compile("Bearer (bbm_[A-Za-z0-9_-]{43})").matcher(approved.body());
            assertTrue(bearer.find());
            assertEquals(200, rpc(anonymous, bearer.group(1), null, LIST).statusCode());
            assertEquals(404, send(ownerClient, confirm).statusCode());
            assertEquals(404, send(ownerClient, request(path).GET().build()).statusCode());
        } finally {
            jdbc.sql("DELETE FROM accounts WHERE id = ?").param(ownerId).update();
        }
    }

    @Test
    void agentPairsWithVerifierAndOnlyOwnerCanApproveExistingPublicSnapshot() throws Exception {
        String owner = "pair-owner-" + UUID.randomUUID() + "@example.test";
        String peer = "pair-peer-" + UUID.randomUUID() + "@example.test";
        long ownerId = account(owner);
        account(peer);
        saveSnapshot(ownerId, 123, "main", false);
        saveSnapshot(ownerId, 124, "main", true);
        var repository = new GitHubClient.Repository(123, "mcp", null, "example/mcp", false, "main", "public");
        when(github.repository(null, 123, "example/mcp")).thenReturn(repository);
        String pairing = CREDENTIAL.replace("mcp-credential", "mcp-pairing");
        String verifier = "x".repeat(43);
        String challenge = McpPairings.challenge(verifier);
        String form = "repository=example%2Fmcp&commit=" + COMMIT + "&challenge=" + challenge;
        try (var agent = client(); var ownerClient = login(owner); var peerClient = login(peer)) {
            assertEquals(404, issue(peerClient, pairing).statusCode());
            assertEquals(404, issue(ownerClient, pairing.replace("123", "124")).statusCode());
            var invitation = issue(ownerClient, pairing);
            assertEquals(201, invitation.statusCode());
            assertFalse(invitation.body().contains("bbm_"));
            String manifestPath = json.readTree(invitation.body()).path("path").asString();
            var manifest = send(agent, request(manifestPath).GET().build());
            assertEquals(200, manifest.statusCode());
            assertFalse(manifest.body().contains("example/mcp") || manifest.body().contains("bbm_"));
            var spec = json.readTree(manifest.body());
            assertEquals("S256", spec.path("challengeMethod").asString());
            assertEquals(403, send(agent, request(manifestPath).header("Origin", "https://other.example").GET().build()).statusCode());
            String start = spec.path("startPath").asString();
            String approval = spec.path("approvalPath").asString();
            String redeem = spec.path("redeemPath").asString();
            assertEquals(404, postForm(agent, start, form.replace(COMMIT, "b".repeat(40))).statusCode());
            var started = postForm(agent, start, form);
            assertEquals(200, started.statusCode());
            String code = json.readTree(started.body()).path("code").asString();
            assertEquals(challenge.substring(0, 8), code);
            assertEquals(404, postForm(agent, start, form.replace(challenge, "b".repeat(43))).statusCode());
            assertEquals(409, postForm(agent, redeem, "verifier=" + verifier).statusCode());
            assertEquals(404, postForm(agent, redeem, "verifier=" + "y".repeat(43)).statusCode());

            assertEquals(401, send(agent, request(approval).GET().build()).statusCode());
            assertEquals(404, send(peerClient, request(approval).GET().build()).statusCode());
            var confirmation = send(ownerClient, request(approval).GET().build());
            assertEquals(200, confirmation.statusCode());
            assertFalse(confirmation.body().contains("bbm_") || confirmation.body().contains(code));
            assertEquals(403, postForm(ownerClient, approval, "code=" + code).statusCode());
            var csrf = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(confirmation.body());
            assertTrue(csrf.find());
            assertEquals(400, postForm(ownerClient, approval, "_csrf=" + csrf.group(1) + "&code=bad-code").statusCode());
            var approved = postForm(ownerClient, approval, "_csrf=" + csrf.group(1) + "&code=" + code);
            assertEquals(200, approved.statusCode());
            assertFalse(approved.body().contains("bbm_"));
            assertEquals(400, postForm(agent, redeem + "?verifier=" + verifier, "").statusCode());
            var redeemed = postForm(agent, redeem, "verifier=" + verifier);
            assertEquals(200, redeemed.statusCode());
            assertEquals("no-store", redeemed.headers().firstValue("Cache-Control").orElseThrow());
            String token = json.readTree(redeemed.body()).path("token").asString();
            assertEquals(200, rpc(agent, token, null, LIST).statusCode());
            assertEquals(404, postForm(agent, redeem, "verifier=" + verifier).statusCode());
            assertEquals(404, send(agent, request(manifestPath).GET().build()).statusCode());
            assertEquals(204, revoke(ownerClient).statusCode());
            assertEquals(401, rpc(agent, token, null, LIST).statusCode());

            String expired = json.readTree(issue(ownerClient, pairing).body()).path("path").asString();
            jdbc.sql("UPDATE mcp_agent_pairings SET expires_at = now() WHERE account_id = ?").param(ownerId).update();
            assertEquals(404, send(agent, request(expired).GET().build()).statusCode());
        } finally {
            jdbc.sql("DELETE FROM accounts WHERE email IN (?, ?)").params(owner, peer).update();
        }
    }

    private HttpResponse<String> postForm(HttpClient client, String path, String form) throws Exception {
        return send(client, request(path).header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form)).build());
    }

    private long account(String email) {
        return jdbc.sql("INSERT INTO accounts(email,password_hash,email_verified_at) VALUES (?,?,now()) RETURNING id")
            .params(email, passwords.encode(PASSWORD)).query(Long.class).single();
    }

    private void saveSnapshot(long account, long id, String branch, boolean isPrivate) {
        jdbc.sql("""
                INSERT INTO repository_connections(account_id,github_repository_id,full_name,branch,commit_sha,private_repository)
                VALUES (?,?,'example/mcp',?,?,?)
                """).params(account, id, branch, COMMIT, isPrivate).update();
        String snapshot = """
            {"pipeline":"polyglot-v2","files":[{"path":"src/state space.py","language":"python",
              "symbols":[{"qualified_name":"readState","kind":"function","span":{"start_line":4,"end_line":6}}]}],
              "edges":[],"unresolved_imports":[]}
            """;
        jdbc.sql("""
                INSERT INTO repository_published_snapshots
                    (account_id,github_repository_id,branch,commit_sha,pipeline,private_repository,snapshot)
                VALUES (?,?,?,?,?,?,CAST(? AS jsonb))
                """).params(account, id, branch, COMMIT, SnapshotWorker.PIPELINE, isPrivate, snapshot).update();
    }

    private HttpClient login(String email) throws Exception {
        var client = client();
        var csrf = csrf(client);
        var request = request("/v1/auth/login").header(csrf.path("headerName").asString(), csrf.path("token").asString())
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("email=" + email + "&password=" + PASSWORD)).build();
        assertEquals(204, send(client, request).statusCode());
        return client;
    }

    private HttpResponse<String> issue(HttpClient client, String path) throws Exception {
        var csrf = csrf(client);
        return send(client, request(path + "&commit=" + COMMIT)
            .header(csrf.path("headerName").asString(), csrf.path("token").asString())
            .POST(HttpRequest.BodyPublishers.noBody()).build());
    }

    private HttpResponse<String> revoke(HttpClient client) throws Exception {
        var csrf = csrf(client);
        return send(client, request(CREDENTIAL).header(csrf.path("headerName").asString(), csrf.path("token").asString())
            .DELETE().build());
    }

    private JsonNode csrf(HttpClient client) throws Exception {
        return json.readTree(send(client, request("/v1/auth/csrf").GET().build()).body());
    }

    private HttpResponse<String> rpc(HttpClient client, String token, String origin, String body) throws Exception {
        var request = request("/mcp").header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json").header("MCP-Protocol-Version", "2025-11-25");
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (origin != null) request.header("Origin", origin);
        return send(client, request.POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10));
    }

    private static HttpClient client() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    }

    private static HttpResponse<String> send(HttpClient client, HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
