package dev.branchbraid.platform;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@RestController
@ConditionalOnProperty(name = "branchbraid.mcp.enabled", havingValue = "true")
class McpController {
    private static final String PROTOCOL = "2025-11-25";
    private static final Set<String> PROTOCOLS = Set.of(PROTOCOL, "2025-06-18", "2025-03-26");
    private static final String SEARCH = "search_code";
    private static final int MAX_REQUEST_BYTES = 16 * 1024;
    private static final String HYBRID = "hybrid_search";
    private static final Map<String, Object> HYBRID_TOOL = tool(HYBRID, "Combine lexical and semantic ranks with bounded, pinned source evidence.");
    private static final String SEMANTIC = "semantic_search";
    private static final Map<String, Object> TOOL = tool(SEARCH, "Find indexed paths, definitions, imports and public source text.");
    private static final Map<String, Object> SEMANTIC_TOOL = tool(SEMANTIC, "Search indexed public passages by meaning and return pinned source evidence.");

    private static final String TRACE = "trace_change";
    private static final Map<String, Object> TRACE_TOOL = tool(TRACE,
        "Find dependent files and related tests for a changed file in the paired snapshot.", "file", 4096);

    private static Map<String, Object> tool(String name, String description) {
        return tool(name, description, "query", 200);
    }

    private static Map<String, Object> tool(String name, String description, String argument, int maxLength) {
        return Map.of(
        "name", name, "description", description,
        "inputSchema", Map.of("type", "object", "required", List.of(argument), "additionalProperties", false,
            "properties", Map.of(argument, Map.of("type", "string", "minLength", 1, "maxLength", maxLength))),
        "annotations", Map.of("readOnlyHint", true));
    }

    private final McpCredentials credentials;
    private final RepositoryIndexing indexing;
    private final ObjectMapper json;
    private final Optional<SemanticRetrieval> semantic;
    private final McpLocalAccess localAccess;

    McpController(McpCredentials credentials, RepositoryIndexing indexing, ObjectMapper json, McpLocalAccess localAccess, Optional<SemanticRetrieval> semantic) {
        this.semantic = semantic;

        this.credentials = credentials;
        this.indexing = indexing;
        this.json = json;
        this.localAccess = localAccess;
    }

    @RequestMapping("/mcp")
    ResponseEntity<?> exchange(HttpServletRequest request) throws IOException {
        if (!localAccess.allows(request)) return empty(HttpStatus.FORBIDDEN);
        var auth = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
        var scope = auth.size() == 1 ? credentials.authenticate(auth.getFirst()).orElse(null) : null;
        if (scope == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"BranchBraid MCP\"").build();
        }
        if (!HttpMethod.POST.matches(request.getMethod())) {
            return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).allow(HttpMethod.POST)
                .cacheControl(CacheControl.noStore()).build();
        }
        if (!jsonContentType(request.getContentType())) return empty(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        var version = request.getHeader("MCP-Protocol-Version");
        if (version != null && !PROTOCOLS.contains(version)) return empty(HttpStatus.BAD_REQUEST);
        if (request.getContentLengthLong() > MAX_REQUEST_BYTES) return empty(HttpStatus.CONTENT_TOO_LARGE);
        byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        if (body.length > MAX_REQUEST_BYTES) return empty(HttpStatus.CONTENT_TOO_LARGE);

        JsonNode message;
        try {
            message = json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(body);
        } catch (JacksonException invalid) {
            return error(HttpStatus.BAD_REQUEST, null, -32700, "Parse error");
        }
        if (message == null || !message.isObject() || !message.path("jsonrpc").isString()
                || !"2.0".equals(message.path("jsonrpc").asString()) || !message.path("method").isString()) {
            return error(HttpStatus.BAD_REQUEST, null, -32600, "Invalid request");
        }

        var id = message.get("id");
        var method = message.path("method").asString();
        if (id == null) {
            return empty(switch (method) {
                case "notifications/initialized", "notifications/cancelled" -> HttpStatus.ACCEPTED;
                default -> HttpStatus.BAD_REQUEST;
            });
        }
        if (!id.isString() && !id.isIntegralNumber()) {
            return error(HttpStatus.BAD_REQUEST, null, -32600, "Invalid request ID");
        }
        var params = message.path("params");
        return switch (method) {
            case "initialize" -> initialize(id, params);
            case "ping" -> result(id, Map.of());
            case "tools/list" -> result(id, Map.of("tools", semantic.isPresent() ? List.of(TOOL, TRACE_TOOL, SEMANTIC_TOOL, HYBRID_TOOL) : List.of(TOOL, TRACE_TOOL)));
            case "tools/call" -> search(id, params, scope);
            default -> error(HttpStatus.OK, id, -32601, "Method not found");
        };
    }

    private ResponseEntity<ObjectNode> initialize(JsonNode id, JsonNode params) {
        String version = params.path("protocolVersion").asString("");
        if (!params.path("protocolVersion").isString() || version.isBlank()
                || !params.path("clientInfo").isObject() || !params.path("capabilities").isObject()) {
            return error(HttpStatus.OK, id, -32602, "Missing initialization parameters");
        }
        return result(id, Map.of("protocolVersion", PROTOCOLS.contains(version) ? version : PROTOCOL,
            "capabilities", Map.of("tools", Map.of("listChanged", false)),
            "serverInfo", Map.of("name", "branchbraid", "version", "0.1.0")));
    }

    private ResponseEntity<ObjectNode> search(JsonNode id, JsonNode params, McpCredentials.Scope scope) {
        var arguments = params.path("arguments");
        var tool = params.path("name").asString("");
        if (TRACE.equals(tool)) return trace(id, arguments, scope);
        var queryNode = arguments.path("query");
        String query = queryNode.asString("").strip();
        boolean byMeaning = (SEMANTIC.equals(tool) || HYBRID.equals(tool)) && semantic.isPresent();
        if ((!SEARCH.equals(tool) && !byMeaning) || !arguments.isObject() || arguments.size() != 1
                || !queryNode.isString() || query.isEmpty() || query.length() > 200) {
            return error(HttpStatus.OK, id, -32602, "Expected an available search tool with a query of 1–200 characters");
        }
        RepositorySearch.Results results;
        try {
            if (byMeaning && HYBRID.equals(tool)) {
                return toolResult(id, semantic.orElseThrow().hybridSearch(scope.email(), scope.repositoryId(),
                    scope.branch(), scope.commit(), query, 5, 2048));
            }
            if (byMeaning) {
                var response = semantic.orElseThrow().search(scope.email(), scope.repositoryId(), scope.branch(), scope.commit(), query, 5);
                return toolResult(id, response);
            }
            results = indexing.search(scope.email(), scope.repositoryId(), scope.branch(), scope.commit(),
                query, "", RepositorySearch.Scope.ALL, 0, null);
        } catch (ResponseStatusException failure) {
            return unavailableIndex(id, failure);
        }
        var files = results.files().stream().map(file -> new FileEvidence(file.path(), file.language(), file.matchCount(),
            file.matches().stream().map(match -> new Evidence(match.kind(), match.label(), match.line(), match.endLine(),
                match.detail(), evidenceUrl(scope, file.path(), match))).toList())).toList();
        var output = new SearchOutput(scope.fullName(), scope.branch(), scope.commit(), results.total(), results.sourceCoverageComplete(), files);
        return toolResult(id, output);
    }

    private ResponseEntity<ObjectNode> trace(JsonNode id, JsonNode arguments, McpCredentials.Scope scope) {
        var path = arguments.path("file");
        String file = path.asString("");
        if (!arguments.isObject() || arguments.size() != 1 || !path.isString() || file.isBlank()
                || file.length() > 4096 || file.chars().anyMatch(Character::isISOControl)) {
            return error(HttpStatus.OK, id, -32602, "Expected one indexed file path");
        }
        try {
            var report = indexing.impact(scope.email(), scope.repositoryId(), scope.branch(), scope.commit(), file, null);
            var traces = report.traces().stream().limit(10).map(item -> new TraceHit(item.path(), item.test(),
                item.steps().stream().map(step -> new TraceStep(step.source(), step.target(), step.line(),
                    githubLine(scope, step.source(), step.line(), step.line()))).toList())).toList();
            return toolResult(id, new TraceOutput(scope.fullName(), scope.branch(), scope.commit(), report.file(),
                report.depth(), report.direct(), report.indirect(), report.tests(), traces,
                report.direct() + report.indirect() > traces.size()));
        } catch (ResponseStatusException failure) {
            return unavailableIndex(id, failure);
        }
    }

    private ResponseEntity<ObjectNode> unavailableIndex(JsonNode id, ResponseStatusException failure) {
        return result(id, Map.of("isError", true, "content", List.of(Map.of("type", "text",
            "text", "The pinned public index or file is unavailable (" + failure.getStatusCode().value() + ")."))));
    }

    private ResponseEntity<ObjectNode> toolResult(JsonNode id, Object output) {
        return result(id, Map.of("isError", false, "structuredContent", output,
            "content", List.of(Map.of("type", "text", "text", json.writeValueAsString(output)))));
    }

    private static String evidenceUrl(McpCredentials.Scope scope, String path, RepositorySearch.Match match) {
        return githubLine(scope, path, match.line(), match.endLine());
    }

    private static String githubLine(McpCredentials.Scope scope, String path, int line, int endLine) {
        var url = UriComponentsBuilder.fromUriString("https://github.com").pathSegment(scope.fullName().split("/"))
            .pathSegment("blob", scope.commit()).pathSegment(path.split("/")).build().encode().toUriString();
        if (line < 1) return url;
        return url + "#L" + line + (endLine > line ? "-L" + endLine : "");
    }

    private static boolean jsonContentType(String value) {
        if (value == null) return false;
        try {
            return MediaType.APPLICATION_JSON.includes(MediaType.parseMediaType(value));
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private ResponseEntity<ObjectNode> result(JsonNode id, Object value) {
        ObjectNode response = envelope(id);
        response.set("result", json.valueToTree(value));
        return jsonResponse(HttpStatus.OK, response);
    }

    private ResponseEntity<ObjectNode> error(HttpStatus status, JsonNode id, int code, String message) {
        ObjectNode response = envelope(id);
        response.putObject("error").put("code", code).put("message", message);
        return jsonResponse(status, response);
    }

    private ObjectNode envelope(JsonNode id) {
        ObjectNode response = json.createObjectNode().put("jsonrpc", "2.0");
        response.set("id", id == null ? json.getNodeFactory().nullNode() : id);
        return response;
    }

    private static ResponseEntity<ObjectNode> jsonResponse(HttpStatus status, ObjectNode body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
            .contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static ResponseEntity<Void> empty(HttpStatus status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
    }

    private record TraceOutput(String repository, String branch, String commit, String file, int depth, int direct,
                               int indirect, int tests, List<TraceHit> traces, boolean truncated) {}
    private record TraceHit(String path, boolean test, List<TraceStep> steps) {}
    private record TraceStep(String from, String to, int line, String url) {}

    private record SearchOutput(String repository, String branch, String commit, int total, boolean sourceCoverageComplete, List<FileEvidence> files) {}
    private record FileEvidence(String path, String language, int matchCount, List<Evidence> matches) {}
    private record Evidence(String kind, String label, int startLine, int endLine, String detail, String url) {}
}
