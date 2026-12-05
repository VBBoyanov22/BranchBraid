package dev.branchbraid.platform;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@EnabledIfEnvironmentVariable(named="BRANCHBRAID_TEST_POSTGRES",matches="true")
class ProjectSetupRaceTest {
    @Autowired JdbcClient jdbc;
    @Autowired Projects projects;
    @Autowired ProjectSetup setup;
    @MockitoBean GitHubClient github;
    private static final ProjectSetup.Proposal PROPOSAL = new ProjectSetup.Proposal("https://github.com/example/parser","main","a".repeat(40));

    @Test
    void twoAgentsCanOnlyFillOneProposalAndTheDatabaseStoresTheDigest() throws Exception {
        String email = account();
        UUID project = projects.create(email,null,null).project().id();
        var issued = setup.issue(email,project);
        var digest = jdbc.sql("SELECT token_hash FROM project_setup_sessions WHERE project_id=?")
            .param(project).query(String.class).single();
        assertEquals(McpCredentials.digest(issued.token()),digest);
        assertFalse(issued.toString().contains(issued.token()));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Integer> submit = () -> {
                start.await();
                try { setup.propose("Bearer "+issued.token(),PROPOSAL); return 202; }
                catch (ResponseStatusException rejected) { return rejected.getStatusCode().value(); }
            };
            var first = pool.submit(submit);
            var second = pool.submit(submit);
            start.countDown();
            assertEquals(java.util.Set.of(202,409),java.util.Set.of(first.get(),second.get()));
        }
        assertFalse(projects.list(email).getFirst().bound());
        verifyNoInteractions(github);
    }

    @Test
    void replacingTheInvitationDuringUpstreamVerificationPreventsAnyWrite() {
        String email = account();
        UUID project = projects.create(email,"Project",null).project().id();
        var old = setup.issue(email,project);
        setup.propose("Bearer "+old.token(),PROPOSAL);
        var repo = new GitHubClient.Repository(83,"parser",null,"example/parser",false,"main","public");
        when(github.repositoryByName(null,"example/parser")).thenReturn(repo);
        when(github.branchCommit(null,repo,"main")).thenAnswer(call -> {
            setup.issue(email,project);
            return PROPOSAL.head();
        });
        var rejected = assertThrows(ResponseStatusException.class, () -> setup.approve(email,project,PROPOSAL));
        assertEquals(409,rejected.getStatusCode().value());
        assertEquals("waiting",setup.status(email,project).state());
        assertFalse(projects.list(email).getFirst().bound());
        assertEquals(0,jdbc.sql("""
            SELECT count(*) FROM repository_connections r JOIN accounts a ON r.account_id=a.id WHERE a.email=?
            """).param(email).query(Integer.class).single());
    }

    private String account() {
        String email = UUID.randomUUID()+"@example.test";
        jdbc.sql("INSERT INTO accounts(email,password_hash,email_verified_at) VALUES (?,'unused',now())").param(email).update();
        return email;
    }
}
