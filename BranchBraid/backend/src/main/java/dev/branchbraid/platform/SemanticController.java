package dev.branchbraid.platform;

import java.security.Principal;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name = "branchbraid.semantic.enabled", havingValue = "true")
@RequestMapping("/v1/github/repositories/{repositoryId}/semantic")
class SemanticController {
    private final SemanticRetrieval retrieval;

    SemanticController(SemanticRetrieval retrieval) { this.retrieval = retrieval; }

    record Search(String query, Integer limit) {}

    record HybridSearch(String query, Integer limit, Integer maxEvidenceBytes) {}

    @PostMapping("/hybrid-search")
    ResponseEntity<HybridRetrieval.Results> hybrid(Principal owner, @PathVariable long repositoryId,
            @RequestParam String branch, @RequestParam String commit, @RequestBody HybridSearch input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(retrieval.hybridSearch(owner.getName(),
            repositoryId, branch, commit, input.query(), input.limit() == null ? 5 : input.limit(),
            input.maxEvidenceBytes() == null ? 2048 : input.maxEvidenceBytes()));
    }

    @PostMapping("/index")
    ResponseEntity<SemanticRetrieval.Coverage> build(Principal owner, @PathVariable long repositoryId,
            @RequestParam String branch, @RequestParam String commit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(retrieval.build(owner.getName(), repositoryId, branch, commit));
    }

    @PostMapping("/search")
    ResponseEntity<SemanticRetrieval.Results> search(Principal owner, @PathVariable long repositoryId,
            @RequestParam String branch, @RequestParam String commit, @RequestBody Search input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(retrieval.search(owner.getName(), repositoryId,
            branch, commit, input.query(), input.limit() == null ? 10 : input.limit()));
    }
}
