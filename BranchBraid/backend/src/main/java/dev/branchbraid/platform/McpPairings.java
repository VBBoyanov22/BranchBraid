package dev.branchbraid.platform;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@ConditionalOnProperty(name = "branchbraid.mcp.enabled", havingValue = "true")
class McpPairings {
    private static final String LIVE_PAIRING = """
        FROM mcp_agent_pairings p
        JOIN accounts a ON a.id = p.account_id
        JOIN repository_connections r USING (account_id, github_repository_id, branch)
        WHERE p.id = :id AND p.expires_at > now() AND a.email_verified_at IS NOT NULL AND NOT r.private_repository
        """;
    private static final String SELECTION = """
        SELECT a.email, p.github_repository_id, r.full_name, p.branch, p.commit_sha, p.code_challenge, p.approved
        """;
    private final JdbcClient jdbc;
    private final McpCredentials credentials;
    private final GitHubClient github;

    McpPairings(JdbcClient jdbc, McpCredentials credentials, GitHubClient github) {
        this.jdbc = jdbc;
        this.credentials = credentials;
        this.github = github;
    }

    Invite invite(String owner, long repositoryId, String branch, String commit) {
        credentials.publicRepository(owner, repositoryId, branch, commit);
        UUID id = UUID.randomUUID();
        return jdbc.sql("""
                INSERT INTO mcp_agent_pairings (account_id, github_repository_id, branch, commit_sha, id, expires_at)
                SELECT r.account_id, r.github_repository_id, r.branch, :commit, :id, now() + interval '10 minutes'
                FROM repository_connections r
                JOIN accounts a ON a.id = r.account_id
                WHERE a.email = :email AND a.email_verified_at IS NOT NULL
                  AND r.github_repository_id = :repository AND r.branch = :branch AND NOT r.private_repository
                ON CONFLICT (account_id, github_repository_id, branch) DO UPDATE
                SET id = EXCLUDED.id, expires_at = EXCLUDED.expires_at, commit_sha = EXCLUDED.commit_sha,
                    code_challenge = NULL, approved = false
                RETURNING expires_at
                """).param("email", owner).param("repository", repositoryId).param("branch", branch)
            .param("commit", commit).param("id", id)
            .query((row, number) -> new Invite(id, row.getObject("expires_at", OffsetDateTime.class)))
            .optional().orElseThrow(McpPairings::unavailable);
    }

    OffsetDateTime expires(UUID id) {
        return jdbc.sql("SELECT p.expires_at\n" + LIVE_PAIRING).param("id", id)
            .query(OffsetDateTime.class).optional().orElseThrow(McpPairings::unavailable);
    }

    String start(UUID id, String repository, String commit, String challenge) {
        if (!repository.matches("[A-Za-z0-9-]{1,39}/[A-Za-z0-9_.-]{1,100}")
                || !commit.matches("[0-9a-f]{40}") || !challenge.matches("[A-Za-z0-9_-]{43}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid workspace or S256 challenge");
        }
        int started = jdbc.sql("""
                UPDATE mcp_agent_pairings p SET code_challenge = :challenge
                FROM accounts a, repository_connections r
                WHERE p.id = :id AND p.expires_at > now() AND (p.code_challenge IS NULL OR p.code_challenge = :challenge)
                  AND p.account_id = a.id AND a.email_verified_at IS NOT NULL
                  AND (r.account_id, r.github_repository_id, r.branch) = (p.account_id, p.github_repository_id, p.branch)
                  AND NOT r.private_repository AND lower(r.full_name) = lower(:repository) AND p.commit_sha = :commit
                """).param("id", id).param("repository", repository).param("commit", commit).param("challenge", challenge).update();
        if (started != 1) throw unavailable();
        return challenge.substring(0, 8);
    }

    Pending review(UUID id, String owner) {
        var pending = jdbc.sql(SELECTION + LIVE_PAIRING + " AND a.email = :owner").param("id", id).param("owner", owner)
            .query(McpPairings::pending).optional().orElseThrow(McpPairings::unavailable);
        credentials.publicRepository(owner, pending.repositoryId(), pending.branch(), pending.commit());
        return pending;
    }

    void approve(UUID id, String owner, String code) {
        var pending = review(id, owner);
        if (pending.challenge() == null || !pending.challenge().substring(0, 8).equals(code)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The agent pairing code did not match");
        }
        int changed = jdbc.sql("""
                UPDATE mcp_agent_pairings p SET approved = true
                FROM accounts a, repository_connections r
                WHERE p.id = :id AND p.expires_at > now() AND p.code_challenge = :challenge
                  AND p.account_id = a.id AND a.email = :owner AND a.email_verified_at IS NOT NULL
                  AND (r.account_id, r.github_repository_id, r.branch) = (p.account_id, p.github_repository_id, p.branch)
                  AND NOT r.private_repository
                """).param("id", id).param("owner", owner).param("challenge", pending.challenge()).update();
        if (changed != 1) throw unavailable();
    }

    @Transactional
    public McpCredentials.Issued redeem(UUID id, String verifier) {
        if (!verifier.matches("[A-Za-z0-9_-]{43,128}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid pairing verifier");
        }
        var pending = jdbc.sql(SELECTION + LIVE_PAIRING + " FOR UPDATE OF p").param("id", id)
            .query(McpPairings::pending).optional().orElseThrow(McpPairings::unavailable);
        if (pending.challenge() == null || !MessageDigest.isEqual(bytes(pending.challenge()), bytes(challenge(verifier)))) {
            throw unavailable();
        }
        if (!pending.approved()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The owner has not approved this pairing");
        }
        if (github.repository(null, pending.repositoryId(), pending.repository()).nonPublic()) throw unavailable();
        var issued = credentials.issue(pending.owner(), pending.repositoryId(), pending.branch(), pending.commit());
        jdbc.sql("DELETE FROM mcp_agent_pairings WHERE id = :id").param("id", id).update();
        return issued;
    }

    static String challenge(String verifier) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes(verifier)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static Pending pending(java.sql.ResultSet row, int number) throws java.sql.SQLException {
        return new Pending(row.getString("email"), row.getLong("github_repository_id"), row.getString("full_name"),
            row.getString("branch"), row.getString("commit_sha"), row.getString("code_challenge"), row.getBoolean("approved"));
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Pairing is unavailable or expired");
    }

    record Invite(UUID id, OffsetDateTime expiresAt) {}
    record Pending(String owner, long repositoryId, String repository, String branch, String commit, String challenge,
                   boolean approved) {}
}
