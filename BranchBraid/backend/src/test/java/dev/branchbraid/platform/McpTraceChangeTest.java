package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class McpTraceChangeTest {
    @Test
    void tracesThePairedCommitAndRejectsOverrides() throws Exception {
        var index = mock(RepositoryIndexing.class);
        var credentials = mock(McpCredentials.class);
        var local = mock(McpLocalAccess.class);
        String commit = "a".repeat(40);
        var scope = new McpCredentials.Scope("reader@example.test", 9, "demo/provider", "main", commit);
        when(credentials.authenticate("Bearer fixture")).thenReturn(Optional.of(scope));
        var controller = new McpController(credentials, index, new ObjectMapper(), local, Optional.empty());
        var step = new RepositoryImpact.Step("tests/test_session.py", "session.py", 12, "session");
        when(index.impact(scope.email(), scope.repositoryId(), scope.branch(), commit, "session.py", null))
            .thenReturn(new RepositoryImpact.Report("session.py", 3, List.of(),
                List.of(new RepositoryImpact.Trace("tests/test_session.py", List.of(step), true)), 1, 0, 1));

        var trace = request(controller, local, "{\"file\":\"session.py\"}").path("result").path("structuredContent");
        assertEquals(commit, trace.path("commit").asString());
        assertEquals(1, trace.path("tests").asInt());
        assertEquals("https://github.com/demo/provider/blob/" + commit + "/tests/test_session.py#L12",
            trace.path("traces").get(0).path("steps").get(0).path("url").asString());
        var override = request(controller, local, "{\"file\":\"session.py\",\"repositoryId\":10}");
        assertEquals(-32602, override.path("error").path("code").asInt());
        verify(index).impact(scope.email(), scope.repositoryId(), scope.branch(), commit, "session.py", null);
        verifyNoMoreInteractions(index);
    }

    private static JsonNode request(McpController controller, McpLocalAccess local, String arguments) throws Exception {
        var request = new MockHttpServletRequest("POST", "/mcp");
        request.setContentType("application/json");
        request.addHeader("Authorization", "Bearer fixture");
        request.setContent("""
            {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"trace_change","arguments":%s}}
            """.formatted(arguments).getBytes(StandardCharsets.UTF_8));
        when(local.allows(request)).thenReturn(true);
        var response = controller.exchange(request);
        assertEquals(200, response.getStatusCode().value());
        return (JsonNode) response.getBody();
    }
}
