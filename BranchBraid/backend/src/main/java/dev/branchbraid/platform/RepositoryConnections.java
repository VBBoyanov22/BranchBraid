package dev.branchbraid.platform;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class RepositoryConnections {
    private final JdbcClient jdbc;

    RepositoryConnections(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    long beginObservation() {
        return jdbc.sql("SELECT nextval('repository_observation_seq')").query(Long.class).single();
    }

    // Reserve observation before contacting GitHub. An older response cannot replace a newer one.
    long save(String email, GitHubClient.Repository repository, String branch, String commit, long observation) {
        return jdbc.sql("""
                INSERT INTO repository_connections AS r
                    (account_id, github_repository_id, full_name, branch, commit_sha, private_repository, observation_id)
                SELECT id, :repositoryId, :fullName, :branch, :commit, :private, :observation
                FROM accounts WHERE email = :email AND email_verified_at IS NOT NULL
                ON CONFLICT (account_id, github_repository_id, branch) DO UPDATE
                SET full_name = EXCLUDED.full_name, commit_sha = EXCLUDED.commit_sha,
                    private_repository = EXCLUDED.private_repository, observation_id = EXCLUDED.observation_id,
                    desired_generation = r.desired_generation + CASE WHEN
                        (r.commit_sha, r.full_name, r.private_repository) IS DISTINCT FROM
                        (EXCLUDED.commit_sha, EXCLUDED.full_name, EXCLUDED.private_repository) THEN 1 ELSE 0 END,
                    active_commit_sha = CASE WHEN r.private_repository = EXCLUDED.private_repository THEN r.active_commit_sha END,
                    active_pipeline = CASE WHEN r.private_repository = EXCLUDED.private_repository THEN r.active_pipeline END
                WHERE r.observation_id < EXCLUDED.observation_id
                RETURNING desired_generation
                """)
            .param("email", email).param("repositoryId", repository.id()).param("fullName", repository.fullName())
            .param("branch", branch).param("commit", commit).param("private", repository.nonPublic())
            .param("observation", observation).query(Long.class).optional().orElse(0L);
    }

    void remove(String email, long repositoryId) {
        jdbc.sql("""
                DELETE FROM repository_connections r USING accounts a
                WHERE r.account_id = a.id AND a.email = :email AND a.email_verified_at IS NOT NULL
                  AND r.github_repository_id = :repositoryId
                """)
            .param("email", email).param("repositoryId", repositoryId).update();
    }

    List<Connection> list(String email, boolean privateAccess) {
        return jdbc.sql("""
                SELECT github_repository_id, full_name, branch, commit_sha, private_repository, active_commit_sha
                FROM repository_connections r JOIN accounts a ON a.id = r.account_id
                WHERE a.email = :email AND a.email_verified_at IS NOT NULL
                  AND (:privateAccess OR NOT r.private_repository)
                ORDER BY r.connected_at DESC, r.github_repository_id, r.branch
                """)
            .param("email", email)
            .param("privateAccess", privateAccess)
            .query((row, index) -> new Connection(Long.toString(row.getLong("github_repository_id")),
                row.getString("full_name"), row.getString("branch"), row.getString("commit_sha"),
                row.getBoolean("private_repository"), row.getString("active_commit_sha")))
            .list();
    }

    record Connection(String repositoryId, String fullName, String branch, String commit, boolean privateRepository, String activeCommit) {}
}
