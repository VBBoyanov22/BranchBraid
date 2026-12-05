package dev.branchbraid.platform;

import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1/projects")
class ProjectController {
    private final Projects projects;

    ProjectController(Projects projects) {
        this.projects = projects;
    }

    @PostMapping
    ResponseEntity<Projects.Project> create(Principal principal,
            @RequestBody(required = false) Create request,
            @RequestHeader(value = "Idempotency-Key", required = false) UUID key) {
        var result = projects.create(principal.getName(), request == null ? null : request.name(), key);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.project());
    }

    @GetMapping
    List<Projects.Project> list(Principal principal) {
        return projects.list(principal.getName());
    }

    @PutMapping("/{id}/connection")
    Projects.Project bind(Principal principal, HttpSession session, @PathVariable UUID id, @RequestBody Binding request) {
        return projects.bind(principal.getName(), id, request.repositoryId(), request.branch(),
            GitHubController.sessionAccess(principal, session));
    }

    record Create(String name) {}
    record Binding(long repositoryId, String branch) {}
}
