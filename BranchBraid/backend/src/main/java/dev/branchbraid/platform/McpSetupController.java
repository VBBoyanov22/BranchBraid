package dev.branchbraid.platform;

import jakarta.servlet.http.HttpSession;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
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
import org.springframework.web.util.WebUtils;

@RestController
@ConditionalOnProperty(name = "branchbraid.mcp.enabled", havingValue = "true")
class McpSetupController {
    private static final String SETUP = McpSetupController.class.getName() + ".pending";
    private static final String SETUP_PATH = "/v1/github/mcp-setup/";
    private static final Duration LIFETIME = Duration.ofMinutes(10);
    private final McpCredentials credentials;

    McpSetupController(McpCredentials credentials) {
        this.credentials = credentials;
    }

    @PostMapping("/v1/github/repositories/{repositoryId}/mcp-setup")
    ResponseEntity<SetupLink> start(Principal principal, HttpSession session, @PathVariable long repositoryId,
            @RequestParam String branch, @RequestParam String commit) {
        String owner = principal.getName();
        String repository = credentials.publicRepository(owner, repositoryId, branch, commit);
        var setup = new Pending(UUID.randomUUID(), owner, repositoryId, repository, branch, commit, Instant.now().plus(LIFETIME));
        synchronized (WebUtils.getSessionMutex(session)) {
            session.setAttribute(SETUP, setup);
        }
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
            .body(new SetupLink(SETUP_PATH + setup.id(), setup.expiresAt()));
    }

    @GetMapping("/v1/github/mcp-setup/{id}")
    ResponseEntity<String> review(Principal principal, HttpSession session, CsrfToken csrf, @PathVariable UUID id) {
        var setup = pending(principal, session, id);
        return page("""
            <h1>Authorize BranchBraid MCP</h1>
            <p>Allow read-only search of %s, branch <code>%s</code>, at commit <code>%s</code>.</p>
            <p>Authorizing this snapshot replaces any existing MCP credential for the branch. The new credential expires after 24 hours.</p>
            <form method="post" action="%s">
              <input type="hidden" name="%s" value="%s">
              <button type="submit">Authorize search</button>
            </form>
            """.formatted(HtmlUtils.htmlEscape(setup.repository()), HtmlUtils.htmlEscape(setup.branch()), setup.commit(),
            SETUP_PATH + setup.id(), HtmlUtils.htmlEscape(csrf.getParameterName()), HtmlUtils.htmlEscape(csrf.getToken())));
    }

    @PostMapping("/v1/github/mcp-setup/{id}")
    ResponseEntity<String> confirm(Principal principal, HttpSession session, @PathVariable UUID id) {
        McpCredentials.Issued issued;
        synchronized (WebUtils.getSessionMutex(session)) {
            var setup = pending(principal, session, id);
            issued = credentials.issue(setup.owner(), setup.repositoryId(), setup.branch(), setup.commit());
            session.removeAttribute(SETUP);
        }
        return page("""
            <h1>BranchBraid MCP authorized</h1>
            <p>Connect your client to <code>http://127.0.0.1:8080/mcp</code> or your forwarded backend port.</p>
            <p>Store this authorization header in your client’s local secret storage. It appears once and expires at <time>%s</time>.</p>
            <pre>Authorization: Bearer %s</pre>
            """.formatted(HtmlUtils.htmlEscape(issued.expiresAt().toString()), HtmlUtils.htmlEscape(issued.token())));
    }

    private static Pending pending(Principal principal, HttpSession session, UUID id) {
        if (session.getAttribute(SETUP) instanceof Pending setup && setup.id().equals(id)
                && setup.owner().equals(principal.getName()) && setup.expiresAt().isAfter(Instant.now())) return setup;
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "MCP setup is missing or expired");
    }

    static ResponseEntity<String> page(String body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .contentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8))
            .header("Content-Security-Policy", "default-src 'none'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'")
            .header("Referrer-Policy", "no-referrer")
            .body("""
                <!doctype html>
                <html lang="en"><head><meta charset="utf-8"><title>BranchBraid MCP setup</title></head>
                <body><main>%s</main></body></html>
                """.formatted(body));
    }

    record SetupLink(String path, Instant expiresAt) {}
    private record Pending(UUID id, String owner, long repositoryId, String repository, String branch,
                           String commit, Instant expiresAt) {}
}
