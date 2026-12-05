package dev.branchbraid.platform;

import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
class ProjectSetup {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String PREFIX = "https://github.com/";
    private static final Pattern URL = Pattern.compile("https://github[.]com/[A-Za-z0-9-]{1,39}/[A-Za-z0-9_.-]{1,100}");
    private static final Pattern TOKEN = Pattern.compile("Bearer (bbs_[A-Za-z0-9_-]{43})");
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final GitHubClient github;
    private final RepositoryConnections connections;
    private final RepositoryIndexing indexing;
    private final Projects projects;

    ProjectSetup(JdbcClient jdbc, TransactionTemplate tx, GitHubClient github, RepositoryConnections connections,
                 RepositoryIndexing indexing, Projects projects) {
        this.jdbc = jdbc; this.tx = tx; this.github = github; this.connections = connections;
        this.indexing = indexing; this.projects = projects;
    }

    @Transactional
    public Issued issue(String email, UUID id) {
        if (owner(email,id,true)) throw conflict("Project already linked");
        byte[] randomness = new byte[32];
        RANDOM.nextBytes(randomness);
        String token = "bbs_" + Base64.getUrlEncoder().withoutPadding().encodeToString(randomness);
        OffsetDateTime expires = jdbc.sql("""
            INSERT INTO project_setup_sessions(project_id,token_hash,expires_at) VALUES (?,?,clock_timestamp()+interval '10 minutes')
            ON CONFLICT(project_id) DO UPDATE SET token_hash=excluded.token_hash, expires_at=excluded.expires_at,
                repository_url=NULL, branch=NULL, head=NULL, approved_at=NULL RETURNING expires_at
            """).params(id,McpCredentials.digest(token)).query(OffsetDateTime.class).single();
        return new Issued(token,expires);
    }

    @Transactional
    public void revoke(String email, UUID id) {
        owner(email,id,true);
        jdbc.sql("DELETE FROM project_setup_sessions WHERE project_id=? AND approved_at IS NULL").param(id).update();
    }

    Status status(String email, UUID id) {
        owner(email,id,false);
        return read(id);
    }

    void propose(String authorization, Proposal proposal) {
        var match = TOKEN.matcher(authorization == null ? "" : authorization);
        if (!match.matches()) throw missing();
        validate(proposal);
        String digest = McpCredentials.digest(match.group(1));
        int updated = jdbc.sql("""
            UPDATE project_setup_sessions s SET repository_url=?,branch=?,head=?
            FROM projects p WHERE s.project_id=p.id AND p.github_repository_id IS NULL AND s.token_hash=?
                AND s.expires_at>clock_timestamp() AND s.head IS NULL
            """).params(proposal.repositoryUrl(),proposal.branch(),proposal.head(),digest).update();
        if (updated != 0) return;
        boolean consumed = jdbc.sql("SELECT EXISTS(SELECT 1 FROM project_setup_sessions WHERE token_hash=? AND expires_at>clock_timestamp() AND head IS NOT NULL)")
            .param(digest).query(Boolean.class).single();
        if (consumed) throw conflict("Proposal already submitted");
        throw missing();
    }

    void approve(String email, UUID id, Proposal reviewed) {
        validate(reviewed);
        if (alreadyApproved(status(email,id),reviewed)) return;
        long observation = connections.beginObservation();
        var repo = github.repositoryByName(null, reviewed.repositoryUrl().substring(PREFIX.length()));
        if (repo.nonPublic()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (!reviewed.head().equals(github.branchCommit(null,repo,reviewed.branch())))
            throw conflict("The public branch HEAD has changed");
        // Do all external I/O before taking the project lock. Recheck owner, expiry and the reviewed proposal under it.
        tx.executeWithoutResult(transaction -> {
            boolean bound = owner(email,id,true);
            if (alreadyApproved(read(id),reviewed)) return;
            if (bound) throw conflict("Project already linked");
            if (connections.save(email,repo,reviewed.branch(),reviewed.head(),observation) == 0)
                throw conflict("The saved connection changed");
            var target = indexing.find(email,repo.id(),reviewed.branch());
            projects.bindVerified(id,target);
            indexing.start(email,repo.id(),reviewed.branch(),null);
            jdbc.sql("UPDATE project_setup_sessions SET approved_at=clock_timestamp() WHERE project_id=?").param(id).update();
        });
    }

    private boolean alreadyApproved(Status state, Proposal reviewed) {
        if (!reviewed.equals(new Proposal(state.repositoryUrl(),state.branch(),state.head())))
            throw conflict("The proposal has changed or expired");
        return state.state().equals("approved");
    }

    private boolean owner(String email, UUID id, boolean lock) {
        return jdbc.sql("""
            SELECT p.github_repository_id IS NOT NULL AS bound FROM projects p JOIN accounts a ON p.account_id=a.id
            WHERE p.id=? AND a.email=? AND a.email_verified_at IS NOT NULL
            """ + (lock ? " FOR UPDATE OF p" : "")).params(id,email).query(Boolean.class).optional().orElseThrow(ProjectSetup::missing);
    }

    private Status read(UUID id) {
        return jdbc.sql("""
            SELECT CASE WHEN approved_at IS NOT NULL THEN 'approved' WHEN head IS NULL THEN 'waiting' ELSE 'proposed' END,
                   repository_url, branch, head, expires_at FROM project_setup_sessions
            WHERE project_id=? AND (expires_at>clock_timestamp() OR approved_at IS NOT NULL)
            """).param(id).query((r,i) -> new Status(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                r.getObject(5,OffsetDateTime.class))).optional().orElse(new Status("inactive",null,null,null,null));
    }

    private static void validate(Proposal proposal) {
        if (proposal == null || proposal.repositoryUrl()==null || !URL.matcher(proposal.repositoryUrl()).matches()
                || proposal.repositoryUrl().endsWith("/.") || proposal.repositoryUrl().endsWith("/..")
                || proposal.head()==null || !proposal.head().matches("[0-9a-f]{40}") || proposal.branch()==null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Expected a public GitHub URL, branch and full commit");
        GitHubController.validateBranch(proposal.branch());
    }

    private static ResponseStatusException conflict(String reason) { return new ResponseStatusException(HttpStatus.CONFLICT,reason); }
    private static ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }
    record Proposal(String repositoryUrl,String branch,String head) {}
    record Status(String state,String repositoryUrl,String branch,String head,OffsetDateTime expiresAt) {}
    record Issued(String token,OffsetDateTime expiresAt) {
        @Override public String toString() { return "Issued[redacted]"; }
    }
}
