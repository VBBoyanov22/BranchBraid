package dev.branchbraid.platform;

import java.security.Principal;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class ApiImpactController {
    private final RepositoryIndexing indexing;

    ApiImpactController(RepositoryIndexing indexing) {
        this.indexing = indexing;
    }

    @GetMapping("/v1/github/api-impact")
    ResponseEntity<ApiImpact.Report> inspect(Principal principal, @RequestParam long provider,
            @RequestParam String beforeBranch, @RequestParam String beforeCommit,
            @RequestParam String afterBranch, @RequestParam String afterCommit,
            @RequestParam long client, @RequestParam String clientBranch, @RequestParam String clientCommit,
            @RequestParam String contract, @RequestParam String route, @RequestParam(defaultValue = "200") String status) {
        if (provider < 1 || client < 1 || provider == client || beforeCommit.equals(afterCommit)
                || !validPin(beforeBranch, beforeCommit) || !validPin(afterBranch, afterCommit)
                || !validPin(clientBranch, clientCommit) || !contract.endsWith(".json") || contract.length() > 4096
                || !route.matches("/[A-Za-z0-9._~/-]{1,199}") || !status.matches("2[0-9]{2}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose two public provider commits and a public client snapshot");
        }
        String email = principal.getName();
        var before = indexing.publicSnapshotSources(email, provider, beforeBranch, beforeCommit);
        var after = indexing.publicSnapshotSources(email, provider, afterBranch, afterCommit);
        var consumer = indexing.publicSnapshotSources(email, client, clientBranch, clientCommit);
        var report = ApiImpact.inspect(before, after, consumer, contract, route, status);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(report);
    }

    private static boolean validPin(String branch, String commit) {
        return !branch.isBlank() && branch.length() <= 255 && !branch.chars().anyMatch(Character::isISOControl)
            && commit.matches("[a-f0-9]{40}");
    }
}
