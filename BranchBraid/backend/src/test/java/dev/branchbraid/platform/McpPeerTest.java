package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.ObjectMapper;

class McpPeerTest {
    @Test
    void defaultRejectsBridgePeerAndConfiguredAddressStillRequiresValidHostOriginAndBearer() throws Exception {
        var credentials = mock(McpCredentials.class);
        var indexing = mock(RepositoryIndexing.class);
        var json = new ObjectMapper();
        var standard = new McpController(credentials, indexing, json, new McpLocalAccess(""), java.util.Optional.empty());
        var compose = new McpController(credentials, indexing, json, new McpLocalAccess("172.20.0.1"), java.util.Optional.empty());
        var request = new MockHttpServletRequest("POST", "/mcp");
        request.setRemoteAddr("172.20.0.1");
        request.setServerName("127.0.0.1");
        assertEquals(HttpStatus.FORBIDDEN, standard.exchange(request).getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, compose.exchange(request).getStatusCode());

        request.setServerName("public.example");
        assertEquals(HttpStatus.FORBIDDEN, compose.exchange(request).getStatusCode());
        request.setServerName("localhost");
        request.addHeader("Origin", "https://public.example");
        assertEquals(HttpStatus.FORBIDDEN, compose.exchange(request).getStatusCode());

        var otherPeer = new MockHttpServletRequest("POST", "/mcp");
        otherPeer.setRemoteAddr("172.20.0.2");
        otherPeer.setServerName("localhost");
        otherPeer.addHeader("X-Forwarded-For", "172.20.0.1");
        assertEquals(HttpStatus.FORBIDDEN, compose.exchange(otherPeer).getStatusCode());
        assertThrows(IllegalArgumentException.class, () -> new McpLocalAccess("172.20.0.0/24"));
        assertThrows(IllegalArgumentException.class, () -> new McpLocalAccess("gateway.example"));
    }
}
