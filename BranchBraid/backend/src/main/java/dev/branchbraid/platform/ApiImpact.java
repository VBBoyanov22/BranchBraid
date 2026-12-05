package dev.branchbraid.platform;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class ApiImpact {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern CLIENT_FILE = Pattern.compile(".*\\.(?:[cm]?[jt]s|jsx|tsx)$");
    private static final String IDENTIFIER = "[A-Za-z_$][A-Za-z0-9_$]*";
    private static final String DECLARATION = "^\\s*(?:const|let|var)\\s+";
    private static final int EVIDENCE_LIMIT = 40;

    private ApiImpact() {}

    static Report inspect(String before, String after, String client, String contract, String route, String status) {
        var oldFields = fields(JSON.readTree(before), contract, route, status);
        var newFields = fields(JSON.readTree(after), contract, route, status);
        var removed = oldFields.stream().filter(field -> !newFields.contains(field)).sorted().toList();
        var added = newFields.stream().filter(field -> !oldFields.contains(field)).sorted().toList();

        var snapshot = JSON.readTree(client);
        var hits = new ArrayList<Evidence>();
        boolean incomplete = snapshot.path("skipped").properties().stream()
            .anyMatch(entry -> !Set.of("binary", "lfs_pointer").contains(entry.getKey()) && entry.getValue().asInt() > 0);
        int scanned = 0;
        var fetch = Pattern.compile(DECLARATION + "(" + IDENTIFIER + ")\\s*=\\s*await\\s+fetch\\(\\s*([\"'])"
            + Pattern.quote(route) + "\\2\\s*\\)\\s*;?\\s*$");
        var decode = Pattern.compile(DECLARATION + "(" + IDENTIFIER + ")\\s*=\\s*await\\s+(" + IDENTIFIER
            + ")\\.json\\(\\)\\s*;?\\s*$");
        String fields = String.join("|", removed.stream().filter(field -> field.matches(IDENTIFIER))
            .map(Pattern::quote).toList());
        for (var file : snapshot.path("files")) {
            String path = file.path("path").asString("");
            if (!CLIENT_FILE.matcher(path).matches()) continue;
            var excerpt = file.path("source_excerpt");
            if (!excerpt.isString() || file.path("source_excerpt_truncated").asBoolean()) incomplete = true;
            if (!excerpt.isString() || excerpt.asString().isBlank()) continue;
            scanned++;
            if (!fields.isEmpty() && hits.size() <= EVIDENCE_LIMIT) trace(path, excerpt.asString(), fetch, decode, fields, hits);
        }
        boolean truncated = hits.size() > EVIDENCE_LIMIT;
        return new Report(removed, added, List.copyOf(hits.subList(0, Math.min(hits.size(), EVIDENCE_LIMIT))),
            scanned, incomplete, truncated);
    }

    private static Set<String> fields(JsonNode snapshot, String contract, String route, String status) {
        for (var file : snapshot.path("files")) {
            if (!contract.equals(file.path("path").asString())) continue;
            var source = file.path("source_excerpt");
            if (!source.isString() || file.path("source_excerpt_truncated").asBoolean()) {
                throw unsupported("The selected OpenAPI file needs a complete public source excerpt in both indexes");
            }
            JsonNode spec;
            try {
                spec = JSON.readTree(source.asString());
            } catch (JacksonException invalid) {
                throw unsupported("The selected contract is not valid OpenAPI JSON");
            }
            if (spec == null || !spec.path("openapi").asString("").startsWith("3.")) {
                throw unsupported("Choose an OpenAPI 3 JSON contract");
            }
            var schema = spec.path("paths").path(route).path("get").path("responses").path(status)
                .path("content").path("application/json").path("schema");
            var properties = schema.path("properties");
            if (!properties.isObject() || properties.size() > 200 || schema.has("$ref") || schema.has("allOf")
                    || schema.has("anyOf") || schema.has("oneOf")) {
                throw unsupported("Both contracts need an inline JSON object response for this GET operation and status");
            }
            var names = new LinkedHashSet<String>();
            properties.properties().forEach(entry -> names.add(entry.getKey()));
            return names;
        }
        throw unsupported("The selected contract file was not indexed in both provider snapshots");
    }

    private static void trace(String path, String source, Pattern fetch, Pattern decode, String fields,
            List<Evidence> hits) {
        var lines = source.lines().toList();
        for (int i = 0; i + 1 < lines.size(); i++) {
            var call = fetch.matcher(lines.get(i));
            if (!call.matches()) continue;
            var body = decode.matcher(lines.get(i + 1));
            if (!body.matches() || !body.group(2).equals(call.group(1))) continue;

            String receiver = Pattern.quote(body.group(1));
            var read = Pattern.compile("(?:^\\s*return\\s+|" + DECLARATION + IDENTIFIER + "\\s*=\\s*)"
                + receiver + "(?:\\?\\.|\\.)(" + fields + ")\\s*;?\\s*$");
            // Only attribute a direct read in the statement following the JSON binding.
            if (i + 2 >= lines.size()) continue;
            var match = read.matcher(lines.get(i + 2));
            if (match.matches()) hits.add(new Evidence(path, i + 1, i + 3, match.group(1)));
            if (hits.size() > EVIDENCE_LIMIT) return;
        }
    }

    private static ResponseStatusException unsupported(String reason) {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, reason);
    }

    record Evidence(String path, int requestLine, int fieldLine, String field) {}
    record Report(List<String> removedFields, List<String> addedFields, List<Evidence> evidence,
                  int scannedFiles, boolean incompleteSource, boolean truncated) {}
}
