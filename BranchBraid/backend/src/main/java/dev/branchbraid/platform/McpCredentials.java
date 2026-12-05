package dev.branchbraid.platform;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@ConditionalOnProperty(name = "branchbraid.mcp.enabled", havingValue = "true")
class McpCredentials {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern BEARER = Pattern.compile("(?i:Bearer) (bbm_[A-Za-z0-9_-]{43})");
    private static final String PUBLISHED_SCOPE = """
        FROM repository_connections r
        JOIN accounts a ON a.id = r.account_id
        WHERE a.email = :email AND a.email_verified_at IS NOT NULL
          AND r.github_repository_id = :repository AND r.branch = :branch AND NOT r.private_repository
          AND EXISTS (
              SELECT 1 FROM repository_published_snapshots s
              WHERE s.account_id = r.account_id AND s.github_repository_id = r.github_repository_id
                AND s.branch = r.branch AND s.commit_sha = :commit AND NOT s.private_repository
                AND s.pipeline IN (:pipeline, 'polyglot-v3', 'polyglot-v2')
          )
        """;
    private final JdbcClient jdbc;

    McpCredentials(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Issued issue(String email, long repositoryId, String branch, String commit) {
        byte[] randomness = new byte[32];
        RANDOM.nextBytes(randomness);
        String token = "bbm_" + Base64.getUrlEncoder().withoutPadding().encodeToString(randomness);
        return forPublicSnapshot("""
                INSERT INTO mcp_credentials (account_id, github_repository_id, branch, commit_sha, token_digest, expires_at)
                SELECT r.account_id, r.github_repository_id, r.branch, :commit, :digest, now() + interval '24 hours'
                """ + PUBLISHED_SCOPE + """
                ON CONFLICT (account_id, github_repository_id, branch) DO UPDATE
                SET commit_sha = EXCLUDED.commit_sha, token_digest = EXCLUDED.token_digest,
                    expires_at = EXCLUDED.expires_at
                RETURNING expires_at
                """, email, repositoryId, branch, commit)
            .param("digest", digest(token))
            .query((row, number) -> new Issued(token, row.getObject("expires_at", OffsetDateTime.class), commit))
            .optional().orElseThrow(McpCredentials::missingSnapshot);
    }

    String publicRepository(String email, long repositoryId, String branch, String commit) {
        return forPublicSnapshot("SELECT r.full_name\n" + PUBLISHED_SCOPE, email, repositoryId, branch, commit)
            .query(String.class).optional().orElseThrow(McpCredentials::missingSnapshot);
    }

    private JdbcClient.StatementSpec forPublicSnapshot(String statement, String email, long repositoryId, String branch,
            String commit) {
        validateBranch(branch);
        if (commit == null || !commit.matches("[0-9a-f]{40}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid commit");
        }
        return jdbc.sql(statement).param("email", email).param("repository", repositoryId)
            .param("branch", branch).param("commit", commit).param("pipeline", SnapshotWorker.PIPELINE);
    }

    private static ResponseStatusException missingSnapshot() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "No ready public index for this commit");
    }

    @Transactional
    public void revoke(String email, long repositoryId, String branch) {
        validateBranch(branch);
        jdbc.sql("""
                DELETE FROM mcp_agent_pairings p USING accounts a
                WHERE p.account_id = a.id AND a.email = :email
                  AND p.github_repository_id = :repository AND p.branch = :branch
                """)
            .param("email", email).param("repository", repositoryId).param("branch", branch).update();
        jdbc.sql("""
                DELETE FROM mcp_credentials m USING accounts a
                WHERE m.account_id = a.id AND a.email = :email
                  AND m.github_repository_id = :repository AND m.branch = :branch
                """)
            .param("email", email).param("repository", repositoryId).param("branch", branch).update();
    }

    private static void validateBranch(String branch) {
        if (branch.isBlank() || branch.length() > 255 || branch.chars().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid branch");
        }
    }

    Optional<Scope> authenticate(String authorization) {
        if (authorization == null) return Optional.empty();
        var match = BEARER.matcher(authorization);
        if (!match.matches()) return Optional.empty();
        return jdbc.sql("""
                SELECT a.email, m.github_repository_id, r.full_name, m.branch, m.commit_sha
                FROM mcp_credentials m
                JOIN accounts a ON a.id = m.account_id
                JOIN repository_connections r USING (account_id, github_repository_id, branch)
                WHERE m.token_digest = :digest AND m.expires_at > now() AND a.email_verified_at IS NOT NULL
                  AND NOT r.private_repository
                  AND EXISTS (
                      SELECT 1 FROM repository_published_snapshots s
                      WHERE s.account_id = m.account_id AND s.github_repository_id = m.github_repository_id
                        AND s.branch = m.branch AND s.commit_sha = m.commit_sha AND NOT s.private_repository
                        AND s.pipeline IN (:pipeline, 'polyglot-v3', 'polyglot-v2')
                  )
                """)
            .param("digest", digest(match.group(1))).param("pipeline", SnapshotWorker.PIPELINE)
            .query((row, number) -> new Scope(row.getString("email"), row.getLong("github_repository_id"),
                row.getString("full_name"), row.getString("branch"), row.getString("commit_sha")))
            .optional();
    }

    static String digest(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    record Issued(String token, OffsetDateTime expiresAt, String commit) {}
    record Scope(String email, long repositoryId, String fullName, String branch, String commit) {}
}
