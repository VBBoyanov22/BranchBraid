package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class ApiImpactTest {
    private static final String CONTRACT = "openapi.json";
    private static final String ROUTE = "/api/session";
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void comparesPinnedContractsAndFindsTheExactClientLines() {
        var client = files(
            file("src/session.ts", """
                export async function sessionExpiry() {
                  const response = await fetch('/api/session');
                  const session = await response.json();
                  return session.expires_at;
                }
                """, false),
            file("src/other.ts", """
                const response = await fetch('/api/other');
                const session = await response.json();
                return session.expires_at;
                """, false),
            file("src/missing.ts", "", true),
            file("src/new.ts", """
                const response = await fetch('/api/session');
                const session = await response.json();
                return session.expiresAt;
                """, false),
            file("src/message.ts", """
                const response = await fetch('/api/session');
                const session = await response.json();
                return "session.expires_at";
                """, false));
        var report = ApiImpact.inspect(contract("expires_at", false), contract("expiresAt", false),
            client, CONTRACT, ROUTE, "200");

        assertEquals(List.of("expires_at"), report.removedFields());
        assertEquals(List.of("expiresAt"), report.addedFields());
        assertEquals(List.of(new ApiImpact.Evidence("src/session.ts", 2, 4, "expires_at")), report.evidence());
        assertEquals(4, report.scannedFiles());
        assertTrue(report.incompleteSource());
    }

    @Test
    void requiresCompleteContractsForTheSameOperation() {
        var error = assertThrows(ResponseStatusException.class, () -> ApiImpact.inspect(
            contract("expires_at", true), contract("expiresAt", false), files(), CONTRACT, ROUTE, "200"));
        assertEquals(422, error.getStatusCode().value());
        var wrongRoute = assertThrows(ResponseStatusException.class, () -> ApiImpact.inspect(
            contract("expires_at", false), contract("expiresAt", false), files(), CONTRACT, "/missing", "200"));
        assertEquals(422, wrongRoute.getStatusCode().value());
    }

    @Test
    void aDeniedClientSnapshotAbortsWithoutReturningProviderData() {
        var index = mock(RepositoryIndexing.class);
        var controller = new ApiImpactController(index);
        String old = "a".repeat(40);
        String proposed = "b".repeat(40);
        String consumer = "c".repeat(40);
        String email = "reviewer@example.test";
        when(index.publicSnapshotSources(email, 1, "main", old)).thenReturn(contract("expires_at", false));
        when(index.publicSnapshotSources(email, 1, "change", proposed)).thenReturn(contract("expiresAt", false));
        when(index.publicSnapshotSources(email, 2, "main", consumer))
            .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND));

        var error = assertThrows(ResponseStatusException.class, () ->
            controller.inspect(() -> email, 1, "main", old, "change", proposed, 2, "main", consumer, CONTRACT, ROUTE, "200"));
        assertEquals(404, error.getStatusCode().value());
        verify(index).publicSnapshotSources(email, 2, "main", consumer);
    }

    private String contract(String field, boolean truncated) {
        String schema = """
            {"openapi":"3.1.0","paths":{"/api/session":{"get":{"responses":{"200":{"content":
              {"application/json":{"schema":{"type":"object","properties":{"%s":{"type":"string"}}}}}
            }}}}}}
            """.formatted(field);
        return files(file(CONTRACT, schema, truncated));
    }

    private String files(Object... files) {
        return json.writeValueAsString(Map.of("files", List.of(files)));
    }

    private static Map<String, Object> file(String path, String source, boolean truncated) {
        return Map.of("path", path, "source_excerpt", source, "source_excerpt_truncated", truncated);
    }
}
