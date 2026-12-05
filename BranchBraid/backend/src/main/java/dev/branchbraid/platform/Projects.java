package dev.branchbraid.platform;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class Projects {
    private static final int FREE_LIMIT = 3;
    private static final String COLUMNS = "p.id, p.name, p.created_at, (p.github_repository_id IS NOT NULL) AS bound";
    private final JdbcClient jdbc;
    private final AccountBilling billing;
    private final RepositoryIndexing indexing;
    private final int subscriberLimit;

    Projects(JdbcClient jdbc, AccountBilling billing, RepositoryIndexing indexing,
             @Value("${branchbraid.projects.subscriber-limit:3}") int subscriberLimit) {
        if (subscriberLimit < FREE_LIMIT) throw new IllegalArgumentException("Subscriber project limit must be at least three");
        this.jdbc = jdbc;
        this.billing = billing;
        this.indexing = indexing;
        this.subscriberLimit = subscriberLimit;
    }

    @Transactional
    public Creation create(String email, String rawName, UUID key) {
        String name = rawName == null || rawName.isBlank() ? "Untitled project" : rawName.strip();
        if (name.codePointCount(0, name.length()) > 100 || name.codePoints().anyMatch(Character::isISOControl))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid project name");
        long account = jdbc.sql("SELECT id FROM accounts WHERE email=? AND email_verified_at IS NOT NULL FOR UPDATE")
            .param(email).query(Long.class).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        if (key != null) {
            var existing = jdbc.sql("SELECT " + COLUMNS + " FROM projects p WHERE account_id=? AND request_key=?")
                .params(account, key).query(Projects::project).optional();
            if (existing.isPresent()) {
                if (!existing.get().name().equals(name))
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency key already used with another name");
                return new Creation(existing.get(), false);
            }
        }
        int limit = billing.status(email).plan().equals("subscribed") ? subscriberLimit : FREE_LIMIT;
        long count = jdbc.sql("SELECT count(*) FROM projects WHERE account_id=?").param(account).query(Long.class).single();
        if (count >= limit) throw new ResponseStatusException(HttpStatus.CONFLICT, "Project allowance reached");
        var created = jdbc.sql("INSERT INTO projects AS p (id,account_id,name,request_key) VALUES (?,?,?,?) RETURNING " + COLUMNS)
            .param(UUID.randomUUID()).param(account).param(name).param(key)
            .query(Projects::project).single();
        return new Creation(created, true);
    }

    List<Project> list(String email) {
        return jdbc.sql("SELECT " + COLUMNS + """
             FROM projects p JOIN accounts a ON a.id=p.account_id
             WHERE a.email=? AND a.email_verified_at IS NOT NULL ORDER BY p.created_at,p.id
            """).param(email).query(Projects::project).list();
    }

    Project bind(String email, UUID id, long repo, String branch, GitHubClient.Access access) {
        if (repo <= 0 || branch == null || branch.isBlank() || branch.length() > 1024)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Repository and branch are required");
        boolean owned = jdbc.sql("""
            SELECT EXISTS(SELECT 1 FROM projects p JOIN accounts a ON a.id=p.account_id
                          WHERE p.id=? AND a.email=? AND a.email_verified_at IS NOT NULL)
            """).params(id,email).query(Boolean.class).single();
        if (!owned) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return bindVerified(id, indexing.authorizedTarget(email, repo, branch, access));
    }

    Project bindVerified(UUID id, RepositoryIndexing.Target target) {
        return jdbc.sql("""
            UPDATE projects AS p SET github_repository_id=r.github_repository_id, branch=r.branch
            FROM repository_connections r
            WHERE p.id=? AND p.account_id=? AND r.account_id=p.account_id AND r.github_repository_id=?
              AND r.branch=? AND r.full_name=? AND r.private_repository=? AND r.desired_generation=?
            RETURNING
            """ + COLUMNS).params(id, target.accountId(), target.repositoryId(), target.branch(), target.fullName(), target.privateRepository(),
                                  target.generation()).query(Projects::project).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Connection changed, retry binding"));
    }

    private static Project project(ResultSet row, int index) throws SQLException {
        return new Project(row.getObject("id", UUID.class), row.getString("name"),
            row.getTimestamp("created_at").toInstant(), row.getBoolean("bound"));
    }

    record Project(UUID id, String name, Instant createdAt, boolean bound) {}
    record Creation(Project project, boolean created) {}
}
