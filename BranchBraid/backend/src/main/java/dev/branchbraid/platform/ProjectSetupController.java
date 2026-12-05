package dev.branchbraid.platform;

import java.security.Principal;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
class ProjectSetupController {
    private final ProjectSetup setup;
    private final HelperDownloads helpers;

    ProjectSetupController(ProjectSetup setup, HelperDownloads helpers) {
        this.setup = setup;
        this.helpers = helpers;
    }

    @GetMapping({"/project-setup", "/v1/project-setup/manifest"})
    Map<String,Object> manifest() {
        return Map.of("version",1,"method","POST","proposalEndpoint","/v1/project-setup/proposals",
            "authorization","Bearer token from the setup link fragment",
            "fields",Map.of("repositoryUrl","Canonical public https://github.com/owner/repository","branch","Local branch tracking the public branch","head","Full lowercase Git commit SHA"),
            "helper", helpers.projectHelper(),
            "instructions", """
                GET helper.path from this same origin without an Authorization header. Save the attachment outside the target working tree.
                Verify the saved bytes against helper.sha256 and review the script before invoking Python 3.10 or later.
                Run the saved helper with inspect --workspace <folder> for read-only detection. Confirm the repository, branch and HEAD with the developer.
                Run it with propose --workspace <folder> and supply the original setup link at the hidden prompt or via --link-stdin.
                Keep the link fragment out of terminal arguments, logs and chat. If there is no suitable public branch, ask the developer how to proceed.
                The owner reviews and approves the proposal in BranchBraid.
                """.strip());
    }

    @PostMapping("/v1/project-setup/proposals")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void propose(@RequestHeader(value="Authorization",required=false) String authorization, @RequestBody ProjectSetup.Proposal proposal) {
        setup.propose(authorization,proposal);
    }

    @PostMapping("/v1/projects/{id}/setup")
    ResponseEntity<ProjectSetup.Issued> issue(Principal principal, @PathVariable UUID id) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(setup.issue(principal.getName(),id));
    }

    @GetMapping("/v1/projects/{id}/setup")
    ResponseEntity<ProjectSetup.Status> status(Principal principal, @PathVariable UUID id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(setup.status(principal.getName(),id));
    }

    @DeleteMapping("/v1/projects/{id}/setup")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(Principal principal, @PathVariable UUID id) { setup.revoke(principal.getName(),id); }

    @PostMapping("/v1/projects/{id}/setup/approve")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void approve(Principal principal,@PathVariable UUID id,@RequestBody ProjectSetup.Proposal reviewed) {
        setup.approve(principal.getName(),id,reviewed);
    }
}
