package dev.branchbraid.platform;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"branchbraid.projects.subscriber-limit=4", "server.servlet.session.cookie.secure=false"})
@EnabledIfEnvironmentVariable(named="BRANCHBRAID_TEST_POSTGRES", matches="true")
class ProjectsIntegrationTest {
    @Autowired Projects projects;
    @Autowired JdbcClient jdbc;
    @MockitoBean GitHubClient github;

    @LocalServerPort int port;
    @Autowired PasswordEncoder passwords;
    @Autowired ObjectMapper json;

    @Test
    void httpCreationRequiresSessionAndCsrfAndCanBeReplayed() throws Exception {
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        var projectUrl = URI.create("http://127.0.0.1:" + port + "/v1/projects");
        assertEquals(401, client.send(HttpRequest.newBuilder(projectUrl).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        String email = account();
        jdbc.sql("UPDATE accounts SET password_hash=? WHERE email=?").params(passwords.encode("projects-demo"),email).update();
        var csrfUrl = projectUrl.resolve("/v1/auth/csrf");
        var handlers = HttpResponse.BodyHandlers.ofString();
        var csrf = json.readTree(client.send(HttpRequest.newBuilder(csrfUrl).GET().build(), handlers).body());
        var login = HttpRequest.newBuilder(projectUrl.resolve("/v1/auth/login"))
            .header(csrf.get("headerName").asString(),csrf.get("token").asString())
            .header("Content-Type","application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("email="+email+"&password=projects-demo")).build();
        assertEquals(204,client.send(login,handlers).statusCode());
        assertEquals(403,client.send(HttpRequest.newBuilder(projectUrl).POST(HttpRequest.BodyPublishers.noBody()).build(),handlers).statusCode());
        csrf = json.readTree(client.send(HttpRequest.newBuilder(csrfUrl).GET().build(), handlers).body());
        var create = HttpRequest.newBuilder(projectUrl)
            .header(csrf.get("headerName").asString(),csrf.get("token").asString())
            .header("Idempotency-Key",UUID.randomUUID().toString()).POST(HttpRequest.BodyPublishers.noBody()).build();
        var result = client.send(create,handlers);
        assertEquals(201,result.statusCode());
        var replay = client.send(create,handlers);
        assertEquals(200,replay.statusCode());
        assertEquals(result.body(), replay.body());
        var listed = client.send(HttpRequest.newBuilder(projectUrl).GET().build(),handlers);
        assertEquals(json.readTree(result.body()),json.readTree(listed.body()).get(0));
    }

    @Test
    void concurrentQuotaAndIdempotentRetries() throws Exception {
        String email = account();
        UUID key = UUID.randomUUID();
        var first = projects.create(email, null, key);
        CountDownLatch start = new CountDownLatch(1);
        var results = new ArrayList<Future<Boolean>>();
        try (var pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 8; i++) results.add(pool.submit(() -> {
                start.await();
                try {
                    projects.create(email, "parallel", UUID.randomUUID());
                    return true;
                } catch (ResponseStatusException denied) {
                    assertEquals(409, denied.getStatusCode().value());
                    return false;
                }
            }));
            start.countDown();
            int created = 0;
            for (var result : results) if (result.get()) created++;
            assertEquals(2, created);
        }
        assertEquals(3, projects.list(email).size());
        var replay = projects.create(email, "  ", key);
        assertFalse(replay.created());
        assertEquals(first.project(), replay.project());
        status(409, () -> projects.create(email, "new name", key));
        jdbc.sql("""
            INSERT INTO account_billing(account_id,stripe_customer_id,paid_until)
            SELECT id,'cus_'||id,now()+interval '1 day' FROM accounts WHERE email=?
            ON CONFLICT(account_id) DO UPDATE SET paid_until=excluded.paid_until
            """).param(email).update();
        assertTrue(projects.create(email,"Subscribed project",null).created());
        status(409, () -> projects.create(email,"Over subscribed cap",null));
    }

    @Test
    void scopeLiveAuthorizationDisconnectAndRelink() {
        String email = account();
        String peer = account();
        var id = projects.create(email, "Parser", null).project().id();
        var peerId = projects.create(peer, "Other", null).project().id();
        assertEquals(1, projects.list(peer).size());
        assertEquals(peerId, projects.list(peer).getFirst().id());
        connect(email, false);
        status(404, () -> projects.bind(peer,id,42,"main",null));
        status(404, () -> projects.bind(peer,peerId,42,"main",null));
        verifyNoInteractions(github);
        when(github.repository(null,42,"owner/parser"))
            .thenReturn(new GitHubClient.Repository(42,"parser",null,"owner/parser",false,"main","public"));
        assertTrue(projects.bind(email,id,42,"main",null).bound());
        assertTrue(projects.bind(email,id,42,"main",null).bound());
        jdbc.sql("DELETE FROM repository_connections WHERE account_id=(SELECT id FROM accounts WHERE email=?)")
            .param(email).update();
        assertFalse(projects.list(email).getFirst().bound());
        connect(email,true);
        status(412, () -> projects.bind(email,id,42,"main",null));
        jdbc.sql("UPDATE repository_connections SET private_repository=false WHERE account_id=(SELECT id FROM accounts WHERE email=?)")
            .param(email).update();
        assertEquals(id,projects.bind(email,id,42,"main",null).id());
    }

    private String account() {
        String email = UUID.randomUUID()+"@example.test";
        jdbc.sql("INSERT INTO accounts(email,password_hash,email_verified_at) VALUES (?,'unused',now())")
            .param(email).update();
        return email;
    }

    private void connect(String email, boolean privateRepo) {
        jdbc.sql("""
            INSERT INTO repository_connections(account_id,github_repository_id,full_name,branch,commit_sha,private_repository)
            SELECT id,42,'owner/parser','main',repeat('a',40),? FROM accounts WHERE email=?
            """).params(privateRepo,email).update();
    }

    private static void status(int expected, Runnable action) {
        var failure = assertThrows(ResponseStatusException.class, action::run);
        assertEquals(expected,failure.getStatusCode().value());
    }
}
