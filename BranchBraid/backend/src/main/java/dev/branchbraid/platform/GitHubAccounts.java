package dev.branchbraid.platform;

import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class GitHubAccounts {
    private final JdbcClient jdbc;

    GitHubAccounts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<String> find(long githubUserId) {
        return jdbc.sql("SELECT email FROM accounts WHERE github_user_id = :id AND email_verified_at IS NOT NULL")
            .param("id", githubUserId)
            .query(String.class)
            .optional();
    }

    Optional<String> create(long githubUserId, String email) {
        int inserted = jdbc.sql("""
                INSERT INTO accounts (email, github_user_id, email_verified_at)
                VALUES (:email, :id, now())
                ON CONFLICT DO NOTHING
                """)
            .param("email", email)
            .param("id", githubUserId)
            .update();
        return inserted == 1 ? Optional.of(email) : find(githubUserId);
    }

    boolean link(String owner, long githubUserId) {
        try {
            return jdbc.sql("""
                    UPDATE accounts SET github_user_id = :id
                    WHERE email = :email AND email_verified_at IS NOT NULL
                      AND (github_user_id IS NULL OR github_user_id = :id)
                    """)
                .param("id", githubUserId)
                .param("email", owner)
                .update() == 1;
        } catch (DuplicateKeyException conflict) {
            return false;
        }
    }
}
