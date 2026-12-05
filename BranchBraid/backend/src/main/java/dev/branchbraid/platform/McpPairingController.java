package dev.branchbraid.platform;

import jakarta.servlet.http.HttpServletRequest;
import java.security.Principal;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.HtmlUtils;

@RestController
@ConditionalOnProperty(name = "branchbraid.mcp.enabled", havingValue = "true")
class McpPairingController {
    private static final String AGENT_PATH = "/mcp/setup/";
    private static final String OWNER_PATH = "/v1/github/mcp-pairing/";
    private final McpPairings pairings;
    private final McpLocalAccess localAccess;
    private final HelperDownloads helpers;

    McpPairingController(McpPairings pairings, McpLocalAccess localAccess, HelperDownloads helpers) {
        this.pairings = pairings;
        this.localAccess = localAccess;
        this.helpers = helpers;
    }

    @PostMapping("/v1/github/repositories/{repositoryId}/mcp-pairing")
    ResponseEntity<Link> invite(Principal principal, @PathVariable long repositoryId,
            @RequestParam String branch, @RequestParam String commit) {
        var invitation = pairings.invite(principal.getName(), repositoryId, branch, commit);
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
            .body(new Link(AGENT_PATH + invitation.id(), invitation.expiresAt()));
    }

    @GetMapping("/mcp/setup/{id}")
    ResponseEntity<Manifest> manifest(HttpServletRequest request, @PathVariable UUID id) {
        requireLocal(request);
        String path = AGENT_PATH + id;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Manifest(
            "branchbraid-local-pairing-v1", "S256", path + "/start", OWNER_PATH + id, path + "/redeem", "/mcp",
            pairings.expires(id), helpers.mcpHelper(), java.util.List.of(
                "GET helper.path from this same origin without an Authorization header. Save outside the working tree, check its SHA-256 against helper.sha256, and review it before running Python 3.10 or later.",
                "Run the saved helper with the pairing manifest URL, --workspace <folder>, and --token-file <new path outside the working tree>.",
                "Use the current Git workspace. Read its GitHub origin and HEAD. If there is no GitHub remote or published commit, ask the owner to connect and index the intended repository first.",
                "Generate 32 random bytes and encode as unpadded base64url to create a verifier. Set challenge to the unpadded base64url SHA-256 digest of the ASCII verifier.",
                "POST a form to startPath on this origin with repository=owner/name, commit=full HEAD SHA and challenge. Show the returned code and approvalPath to the owner.",
                "After the owner approves in their signed-in browser, POST verifier as a form body to redeemPath. HTTP 409 means approval is pending. Stop when expiresAt is reached.",
                "Store the returned token in the client's local secret store or a user-only file outside the repository. Configure a Streamable HTTP MCP server at mcpPath on this origin using the bearer token. Keep the token out of URLs, logs and chat.",
                "Initialize the MCP client, list tools, then call search_code with a query and check its commit against HEAD.")));
    }

    @PostMapping("/mcp/setup/{id}/start")
    ResponseEntity<Started> start(HttpServletRequest request, @PathVariable UUID id, @RequestParam String repository,
            @RequestParam String commit, @RequestParam String challenge) {
        requireLocal(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(new Started(pairings.start(id, repository, commit, challenge)));
    }

    @PostMapping(value = "/mcp/setup/{id}/redeem", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    ResponseEntity<McpCredentials.Issued> redeem(HttpServletRequest request, @PathVariable UUID id,
            @RequestParam String verifier) {
        requireLocal(request);
        if (request.getQueryString() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Send the pairing verifier in the form body");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(pairings.redeem(id, verifier));
    }

    @GetMapping("/v1/github/mcp-pairing/{id}")
    ResponseEntity<String> review(Principal principal, CsrfToken csrf, @PathVariable UUID id) {
        var pending = pairings.review(id, principal.getName());
        String confirmation = pending.approved() ? "<p>The agent can now retrieve its credential.</p>"
            : pending.challenge() == null ? "<p>The agent has not started yet. Reload after it shows a pairing code.</p>"
            : """
                <form method="post" action="%s">
                  <input type="hidden" name="%s" value="%s">
                  <label for="pairing-code">Pairing code shown by your agent</label>
                  <input id="pairing-code" name="code" required minlength="8" maxlength="8" autocomplete="off">
                  <button type="submit">Authorize search</button>
                </form>
                """.formatted(OWNER_PATH + id, HtmlUtils.htmlEscape(csrf.getParameterName()), HtmlUtils.htmlEscape(csrf.getToken()));
        return McpSetupController.page("""
            <h1>Connect an agent to BranchBraid</h1>
            <p>Allow read-only search of %s, branch <code>%s</code>, at commit <code>%s</code>.</p>
            <p>When the agent retrieves its credential, it replaces any other MCP credential for this branch.</p>
            %s
            """.formatted(HtmlUtils.htmlEscape(pending.repository()), HtmlUtils.htmlEscape(pending.branch()),
            pending.commit(), confirmation));
    }

    @PostMapping("/v1/github/mcp-pairing/{id}")
    ResponseEntity<String> approve(Principal principal, @PathVariable UUID id, @RequestParam String code) {
        pairings.approve(id, principal.getName(), code);
        return McpSetupController.page("<h1>Agent approved</h1><p>Return to your agent to complete the connection.</p>");
    }

    private void requireLocal(HttpServletRequest request) {
        if (!localAccess.allows(request)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    record Link(String path, OffsetDateTime expiresAt) {}
    record Manifest(String protocol, String challengeMethod, String startPath, String approvalPath, String redeemPath,
                    String mcpPath, OffsetDateTime expiresAt, HelperDownloads.Description helper,
                    java.util.List<String> instructions) {}
    record Started(String code) {}
}
