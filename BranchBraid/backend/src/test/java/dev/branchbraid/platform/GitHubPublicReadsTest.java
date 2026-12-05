package dev.branchbraid.platform;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class GitHubPublicReadsTest {
    private static final String URL = "https://api.github.com/repos/example/demo";
    private static final String PUBLIC = """
        {"id":1,"name":"demo","owner":{"id":1,"login":"example"},"full_name":"example/demo",
         "private":false,"default_branch":"main","visibility":"public"}
        """;
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer remote = MockRestServiceServer.bindTo(builder).build();

    private GitHubClient client(String id, String secret) {
        return new GitHubClient(builder.build(), "", "", "", "", id, secret);
    }

    @Test
    void publicUsesDedicatedCredentialsAndPrivateKeepsUserBearer() {
        var client = client("public", "fixture");
        remote.expect(requestTo(URL)).andExpect(header("Authorization", "Basic cHVibGljOmZpeHR1cmU="))
            .andRespond(withSuccess(PUBLIC, MediaType.APPLICATION_JSON));
        remote.expect(requestTo(URL)).andExpect(header("Authorization", "Bearer user-fixture"))
            .andRespond(withSuccess(PUBLIC, MediaType.APPLICATION_JSON));
        client.repositoryByName(null, "example/demo");
        client.repositoryByName(new GitHubClient.Access(1, "example", "user-fixture", Instant.MAX), "example/demo");
        remote.verify();
    }

    @Test
    void anonymousFallbackAndAuthenticatedPublicReadsBothEnforceVisibility() {
        String hidden = PUBLIC.replace("false", "true").replace("public", "private");
        remote.expect(requestTo(URL)).andExpect(headerDoesNotExist("Authorization"))
            .andRespond(withSuccess(hidden, MediaType.APPLICATION_JSON));
        remote.expect(requestTo(URL)).andExpect(header("Authorization", "Basic cHVibGljOmZpeHR1cmU="))
            .andRespond(withSuccess(hidden, MediaType.APPLICATION_JSON));
        for (var client : java.util.List.of(client("", ""), client("public", "fixture"))) {
            assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> client.repositoryByName(null, "example/demo")).getStatusCode().value());
        }
        remote.verify();
    }
}
