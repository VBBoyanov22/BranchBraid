package dev.branchbraid.platform;

import java.security.Principal;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/github/repositories/{repositoryId}/mcp-credential")
@ConditionalOnProperty(name = "branchbraid.mcp.enabled", havingValue = "true")
class McpCredentialController {
    private final McpCredentials credentials;

    McpCredentialController(McpCredentials credentials) {
        this.credentials = credentials;
    }

    @PostMapping
    ResponseEntity<McpCredentials.Issued> issue(Principal principal, @PathVariable long repositoryId,
            @RequestParam String branch, @RequestParam String commit) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
            .body(credentials.issue(principal.getName(), repositoryId, branch, commit));
    }

    @DeleteMapping
    ResponseEntity<Void> revoke(Principal principal, @PathVariable long repositoryId, @RequestParam String branch) {
        credentials.revoke(principal.getName(), repositoryId, branch);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
