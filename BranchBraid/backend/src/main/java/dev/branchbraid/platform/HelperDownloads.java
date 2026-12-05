package dev.branchbraid.platform;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class HelperDownloads {
    private static final String PROJECT_FILE = "branchbraid-project-setup.py";
    private static final String MCP_FILE = "branchbraid-mcp-pair.py";
    static final String PROJECT_PATH = "/v1/project-setup/helpers/" + PROJECT_FILE;
    static final String MCP_PATH = "/v1/project-setup/helpers/" + MCP_FILE;
    private final Asset project = load(PROJECT_FILE, PROJECT_PATH);
    private final Asset mcp = load(MCP_FILE, MCP_PATH);

    Description projectHelper() {
        return project.description();
    }

    Description mcpHelper() {
        return mcp.description();
    }

    @GetMapping(PROJECT_PATH)
    ResponseEntity<byte[]> projectAttachment() {
        return attachment(project);
    }

    @GetMapping(MCP_PATH)
    ResponseEntity<byte[]> mcpAttachment() {
        return attachment(mcp);
    }

    private static ResponseEntity<byte[]> attachment(Asset asset) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
            .contentLength(asset.bytes().length)
            .header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(asset.description().filename()).build().toString())
            .header("X-Content-Type-Options", "nosniff")
            .body(asset.bytes());
    }

    private static Asset load(String filename, String path) {
        try (var source = new ClassPathResource("helpers/" + filename).getInputStream()) {
            byte[] bytes = source.readAllBytes();
            String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            return new Asset(new Description(filename, path, sha256), bytes);
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Could not load packaged helper " + filename, failure);
        }
    }

    record Description(String filename, String path, String sha256) {}
    private record Asset(Description description, byte[] bytes) {}
}
