package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import java.security.Principal;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

class GitHubConnectionTest {
    private static final String API = "https://api.github.com";
    private static final String PAGE = "?per_page=100&page=1";
    private static final Principal OWNER = () -> "owner@example.test";
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer remote = MockRestServiceServer.bindTo(builder).build();
    private final GitHubAccounts accounts = mock(GitHubAccounts.class);
    private final RepositoryConnections connections = mock(RepositoryConnections.class);
    private final AccountBilling billing = mock(AccountBilling.class);
    private final GitHubClient github = new GitHubClient(builder.build(), "test-client", "test-secret",
        "branchbraid-test", "http://127.0.0.1:5173/v1/github/callback", "", "");
    private final GitHubController controller = new GitHubController(github, accounts, billing, connections,
        mock(RepositoryIndexing.class), mock(RepositoryBranchIndexing.class), mock(ChangeReviews.class), mock(RepositoryHistory.class));

    @Test
    void discoversEveryPageWithPinnedCommitsAndSlashBranchNames() {
        var repo = new GitHubClient.Repository(40, "example", new GitHubClient.Account(123, "dev-user"),
            "dev-user/example", false, "main", "public");
        String first = "a".repeat(40);
        String second = "b".repeat(40);
        String names = IntStream.range(0, 100)
            .mapToObj(index -> branchJson("feature/" + index, first))
            .collect(Collectors.joining(",", "[", "]"));
        String path = API + "/repos/dev-user/example/branches?per_page=100&page=";
        remote.expect(requestTo(path + "1")).andRespond(withSuccess(names, MediaType.APPLICATION_JSON));
        remote.expect(requestTo(path + "2")).andRespond(withSuccess(
            "[" + branchJson("release/canary", second) + "]", MediaType.APPLICATION_JSON));

        var heads = github.branchHeads(null, repo);

        assertEquals(101, heads.size());
        assertEquals("feature/0", heads.getFirst().name());
        assertEquals(second, heads.getLast().commit().sha());
        assertEquals("release/canary", heads.getLast().name());
        remote.verify();
    }

    private static String branchJson(String name, String sha) {
        return """
            {"name":"%s","commit":{"sha":"%s"}}
            """.formatted(name, sha);
    }

    @Test
    void callbackStateIsBoundToOneSessionAndConsumedOnce() {
        var session = new MockHttpSession();
        var authorization = controller.authorize(OWNER, session).url();
        var parameters = UriComponentsBuilder.fromUri(authorization).build().getQueryParams();
        String state = parameters.getFirst("state");
        assertEquals("S256", parameters.getFirst("code_challenge_method"));
        assertEquals(43, parameters.getFirst("code_challenge").length());
        assertEquals("/connect-repository?github=error", callback(
            OWNER, new MockHttpSession(), state, "code", null).getHeaders().getLocation().toString());
        assertEquals("/connect-repository?github=error", callback(
            OWNER, session, "wrong", "code", null).getHeaders().getLocation().toString());
        allowAuthorization();
        assertEquals("/connect-repository?github=connected", callback(
            OWNER, session, state, "code", null).getHeaders().getLocation().toString());
        assertEquals("/connect-repository?github=error", callback(
            OWNER, session, state, "replay", null).getHeaders().getLocation().toString());
        assertNull(controller.connection(() -> "other@example.test", session).login());
        assertEquals("dev-user", controller.connection(OWNER, session).login());
        remote.verify();
    }

    @Test
    void listsOnlyInstallationRepositoriesAndRejectsUnlistedBranchRequests() {
        when(billing.privateAccess(OWNER.getName())).thenReturn(true);
        var session = new MockHttpSession();
        var authorization = controller.authorize(OWNER, session).url();
        var state = UriComponentsBuilder.fromUri(authorization).build().getQueryParams().getFirst("state");
        allowAuthorization();
        expectGet("/user/installations" + PAGE, """
            {"installations":[{"id":7},{"id":8}]}
            """);
        expectGet("/user/installations/7/repositories" + PAGE, """
            {"repositories":[{"id":40,"name":"internal","owner":{"id":123,"login":"dev-user"},
             "full_name":"dev-user/internal","private":true,"default_branch":"main"}]}
            """);
        expectGet("/user/installations/8/repositories" + PAGE, """
            {"repositories":[{"id":41,"name":"public","owner":{"id":123,"login":"dev-user"},
             "full_name":"dev-user/public","private":false,"default_branch":"trunk"}]}
            """);
        expectGet("/repos/dev-user/internal/branches" + PAGE, """
            [{"name":"main"},{"name":"develop"}]
            """);
        expectGet("/user/installations" + PAGE, """
            {"installations":[{"id":7}]}
            """);
        expectGet("/user/installations/7/repositories" + PAGE, """
            {"repositories":[{"id":40,"name":"internal","owner":{"id":123,"login":"dev-user"},
             "full_name":"dev-user/internal","private":true,"default_branch":"main"},
             {"id":41,"name":"public","owner":{"id":123,"login":"dev-user"},
             "full_name":"dev-user/public","private":false,"default_branch":"trunk"}]}
            """);
        expectGet("/repos/dev-user/public", """
            {"id":41,"private":false,"visibility":"public"}
            """);
        expectGet("/repos/dev-user/public/branches" + PAGE, """
            [{"name":"trunk"}]
            """);
        expectGet("/repos/dev-user/public", """
            {"id":41,"private":true,"visibility":"private"}
            """);
        callback(OWNER, session, state, "code", null);
        assertEquals(404, assertThrows(ResponseStatusException.class,
            () -> controller.branches(OWNER, session, 40)).getStatusCode().value());
        assertEquals(List.of(
            new GitHubController.RepositoryView("40", "dev-user/internal", true, "main"),
            new GitHubController.RepositoryView("41", "dev-user/public", false, "trunk")),
            controller.repositories(OWNER, session));
        assertEquals(List.of("main", "develop"), controller.branches(OWNER, session, 40));
        assertEquals(404, assertThrows(ResponseStatusException.class,
            () -> controller.branches(OWNER, session, 99)).getStatusCode().value());
        when(billing.privateAccess(OWNER.getName())).thenReturn(false);
        assertEquals(403, assertThrows(ResponseStatusException.class,
            () -> controller.branches(OWNER, session, 40)).getStatusCode().value());
        assertEquals(List.of(new GitHubController.RepositoryView("41", "dev-user/public", false, "trunk")),
            controller.repositories(OWNER, session));
        assertEquals(List.of("trunk"), controller.branches(OWNER, session, 41));
        assertEquals(403, assertThrows(ResponseStatusException.class,
            () -> controller.branches(OWNER, session, 41)).getStatusCode().value());
        remote.verify();
    }

    @Test
    void connectsOnlyAListedRepositoryAndPinsTheVerifiedBranchHead() {
        when(connections.beginObservation()).thenReturn(23L);
        when(connections.save(anyString(), any(), anyString(), anyString(), eq(23L))).thenReturn(1L);
        when(billing.privateAccess(OWNER.getName())).thenReturn(true);
        var session = new MockHttpSession();
        var state = state(controller.authorize(OWNER, session));
        allowAuthorization();
        expectGet("/user/installations" + PAGE, """
            {"installations":[{"id":7}]}
            """);
        String repo = """
            {"id":40,"name":"internal","owner":{"id":123,"login":"dev-user"},
             "full_name":"dev-user/internal","private":true,"default_branch":"main","visibility":"private"}
            """;
        expectGet("/user/installations/7/repositories" + PAGE, "{\"repositories\":[" + repo + "]}");
        expectGet("/repos/dev-user/internal", repo);
        expectGet("/repos/dev-user/internal/branches/release%2Fcanary", """
            {"name":"release/canary","commit":{"sha":"1234567890123456789012345678901234567890"}}
            """);
        expectGet("/repos/dev-user/internal", repo);
        callback(OWNER, session, state, "code", null);
        assertEquals(404, assertThrows(ResponseStatusException.class,
            () -> controller.connect(OWNER, session, 40, "release/canary")).getStatusCode().value());
        controller.repositories(OWNER, session);
        assertEquals(404, assertThrows(ResponseStatusException.class,
            () -> controller.connect(OWNER, session, 99, "release/canary")).getStatusCode().value());
        controller.connect(OWNER, session, 40, "release/canary");
        verify(connections).beginObservation();
        verify(connections).save(eq(OWNER.getName()), argThat(selected -> selected.id() == 40),
            eq("release/canary"), eq("1234567890123456789012345678901234567890"), eq(23L));
        when(billing.privateAccess(OWNER.getName())).thenReturn(false);
        assertEquals(403, assertThrows(ResponseStatusException.class,
            () -> controller.connect(OWNER, session, 40, "release/canary")).getStatusCode().value());
        verifyNoMoreInteractions(connections);
        remote.verify();
    }

    @Test
    void connectsAnotherOwnersPublicRepositoryWithoutGitHubAuthorization() {
        when(connections.beginObservation()).thenReturn(23L);
        when(connections.save(anyString(), any(), anyString(), anyString(), eq(23L))).thenReturn(1L);
        var session = new MockHttpSession();
        String repo = sharedRepository(false);
        remote.expect(org.springframework.test.web.client.ExpectedCount.times(3),
            requestTo(API + "/repos/other-team/shared"))
            .andExpect(headerDoesNotExist("Authorization"))
            .andRespond(withSuccess(repo, MediaType.APPLICATION_JSON));
        remote.expect(requestTo(API + "/repos/other-team/shared/branches" + PAGE))
            .andExpect(headerDoesNotExist("Authorization"))
            .andRespond(withSuccess("[{\"name\":\"main\"}]", MediaType.APPLICATION_JSON));
        remote.expect(requestTo(API + "/repos/other-team/shared/branches/main"))
            .andExpect(headerDoesNotExist("Authorization"))
            .andRespond(withSuccess(branchJson("main", "a".repeat(40)), MediaType.APPLICATION_JSON));

        var found = controller.repositoryByName(OWNER, session, "other-team/shared").getBody();
        assertEquals(new GitHubController.RepositoryView("52", "other-team/shared", false, "main"), found);
        assertEquals(List.of("main"), controller.namedRepositoryBranches(OWNER, session, "other-team/shared").getBody());
        controller.connectNamedRepository(OWNER, session, "other-team/shared", 52, "main");
        verify(connections).beginObservation();
        verify(connections).save(eq(OWNER.getName()), argThat(selected -> selected.id() == 52), eq("main"), eq("a".repeat(40)), eq(23L));
        remote.verify();
    }

    @Test
    void usesCollaboratorAccessForPrivateRepositoriesAndRechecksThePlanAndIdentity() {
        when(connections.beginObservation()).thenReturn(23L);
        when(connections.save(anyString(), any(), anyString(), anyString(), eq(23L))).thenReturn(1L);
        var session = new MockHttpSession();
        var state = state(controller.authorize(OWNER, session));
        allowAuthorization();
        String repo = sharedRepository(true);
        expectGet("/repos/other-team/shared", repo);
        expectGet("/repos/other-team/shared", repo);
        expectGet("/repos/other-team/shared", repo);
        expectGet("/repos/other-team/shared/branches/main", branchJson("main", "b".repeat(40)));
        expectGet("/repos/other-team/shared", repo);
        callback(OWNER, session, state, "code", null);
        when(billing.privateAccess(OWNER.getName())).thenReturn(true);

        assertTrue(controller.repositoryByName(OWNER, session, "other-team/shared").getBody().privateRepository());
        assertEquals(409, assertThrows(ResponseStatusException.class,
            () -> controller.connectNamedRepository(OWNER, session, "other-team/shared", 53, "main"))
            .getStatusCode().value());
        controller.connectNamedRepository(OWNER, session, "other-team/shared", 52, "main");
        verify(connections).beginObservation();
        verify(connections).save(eq(OWNER.getName()), argThat(selected -> selected.nonPublic()), eq("main"), eq("b".repeat(40)), eq(23L));
        when(billing.privateAccess(OWNER.getName())).thenReturn(false);
        assertEquals(403, assertThrows(ResponseStatusException.class,
            () -> controller.connectNamedRepository(OWNER, session, "other-team/shared", 52, "main"))
            .getStatusCode().value());
        verifyNoMoreInteractions(connections);
        remote.verify();
    }

    @Test
    void rejectsPrivateLookupWhenGitHubDoesNotGrantTheAppAccess() {
        var session = new MockHttpSession();
        var state = state(controller.authorize(OWNER, session));
        allowAuthorization();
        remote.expect(requestTo(API + "/repos/other-team/shared"))
            .andExpect(header("Authorization", "Bearer fake-token"))
            .andRespond(withResourceNotFound());
        remote.expect(requestTo(API + "/repos/other-team/shared"))
            .andExpect(headerDoesNotExist("Authorization"))
            .andRespond(withResourceNotFound());
        callback(OWNER, session, state, "code", null);

        assertEquals(403, assertThrows(ResponseStatusException.class,
            () -> controller.repositoryByName(OWNER, session, "other-team/shared")).getStatusCode().value());
        verifyNoInteractions(connections);
        remote.verify();
    }

    @Test
    void savedPrivateBranchesRequireFreshRepositoryIdentityAndVisibility() {
        var open = new RepositoryConnections.Connection("45", "org/open", "main", "public-head", false, null);
        var main = new RepositoryConnections.Connection("52", "other-team/shared", "main", "secret-head", true, null);
        var other = new RepositoryConnections.Connection("52", "other-team/shared", "release", "release-head", true, null);
        var renamed = new RepositoryConnections.Connection("52", "old-team/shared", "old", "old-head", true, null);
        var gone = new RepositoryConnections.Connection("51", "org/gone", "hidden", "hidden-head", true, null);
        when(billing.privateAccess(OWNER.getName())).thenReturn(true);
        when(connections.list(OWNER.getName(), false)).thenReturn(List.of(open));
        when(connections.list(OWNER.getName(), true)).thenReturn(List.of(open, main, other, renamed, gone));
        var session = new MockHttpSession();
        assertEquals(List.of(open), controller.savedConnections(OWNER, session));
        var state = state(controller.authorize(OWNER, session));
        allowAuthorization();
        expectGet("/user/repos" + PAGE, "[" + sharedRepository(true) + "]");
        expectGet("/user/repos" + PAGE, "[]");
        callback(OWNER, session, state, "code", null);
        assertEquals(List.of(open, main, other), controller.savedConnections(OWNER, session));
        assertEquals(List.of(open), controller.savedConnections(OWNER, session));
        when(billing.privateAccess(OWNER.getName())).thenReturn(false);
        assertEquals(List.of(open), controller.savedConnections(OWNER, session));
        remote.verify();
    }

    private static String sharedRepository(boolean privateRepo) {
        return """
            {"id":52,"name":"shared","owner":{"id":456,"login":"other-team"},"full_name":"other-team/shared",
             "private":%s,"default_branch":"main","visibility":"%s"}
            """.formatted(privateRepo, privateRepo ? "private" : "public");
    }

    @Test
    void createsAccountWithVerifiedPrimaryEmailAndRotatesTheSession() {
        var session = new MockHttpSession();
        var previousId = session.getId();
        var state = state(controller.signIn(null, session, true));
        allowAuthorization();
        expectVerifiedEmail();
        when(accounts.create(123, "new@example.test")).thenReturn(Optional.of("new@example.test"));

        assertEquals("/workspace",
            callback(null, session, state, "code", null).getHeaders().getLocation().toString());
        assertNotEquals(previousId, session.getId());
        var context = (SecurityContext)
            session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        assertEquals("new@example.test", context.getAuthentication().getName());
        assertEquals("dev-user", controller.connection(() -> "new@example.test", session).login());
        remote.verify();
    }

    @Test
    void existingEmailRequiresExplicitLinking() {
        var session = new MockHttpSession();
        var state = state(controller.signIn(null, session, false));
        allowAuthorization();
        expectVerifiedEmail();

        assertEquals("/login?github=account-exists",
            callback(null, session, state, "code", null).getHeaders().getLocation().toString());
        assertNull(session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY));
        remote.verify();
    }

    @Test
    void linksOnlyForTheAccountThatStartedTheFlowAndSignsInById() {
        var session = new MockHttpSession();
        var state = state(controller.link(OWNER, session));
        allowAuthorization();
        allowAuthorization();
        when(accounts.link(OWNER.getName(), 123)).thenReturn(true);

        assertEquals("/account?github=linked",
            callback(OWNER, session, state, "code", null).getHeaders().getLocation().toString());
        verify(accounts).link(OWNER.getName(), 123);

        var anonymous = new MockHttpSession();
        var loginState = state(controller.signIn(null, anonymous, false));
        when(accounts.find(123)).thenReturn(Optional.of(OWNER.getName()));

        assertEquals("/workspace",
            callback(null, anonymous, loginState, "code", null).getHeaders().getLocation().toString());
        remote.verify();
    }

    private ResponseEntity<Void> callback(Principal principal, MockHttpSession session,
                                           String state, String code, String error) {
        if (principal != null) {
            var auth = UsernamePasswordAuthenticationToken.authenticated(principal.getName(), null,
                AuthorityUtils.createAuthorityList("ROLE_USER"));
            session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(auth));
        }
        var request = new MockHttpServletRequest();
        request.setSession(session);
        return controller.callback(principal, session, request, new MockHttpServletResponse(), state, code, error);
    }

    private static String state(GitHubController.Authorization authorization) {
        return UriComponentsBuilder.fromUri(authorization.url()).build().getQueryParams().getFirst("state");
    }

    private void expectVerifiedEmail() {
        expectGet("/user/emails" + PAGE, """
            [{"email":"unverified@example.test","primary":true,"verified":false},
             {"email":"other@example.test","primary":false,"verified":true},
             {"email":"New@example.test","primary":true,"verified":true}]
            """);
    }

    private void allowAuthorization() {
        remote.expect(requestTo("https://github.com/login/oauth/access_token"))
            .andExpect(method(HttpMethod.POST))
            .andRespond(withSuccess("""
                {"access_token":"fake-token","expires_in":28800}
                """, MediaType.APPLICATION_JSON));
        expectGet("/user", """
            {"id":123,"login":"dev-user"}
            """);
    }

    @Test
    void listsPullRequestsFromGitHubSummaryResponsesWithoutChangedFileCounts() {
        var repo = new GitHubClient.Repository(40, "example", new GitHubClient.Account(123, "dev-user"),
            "dev-user/example", true, "main", "private");
        var access = new GitHubClient.Access(123, "dev-user", "fake-token", java.time.Instant.MAX);
        expectGet("/repos/dev-user/example/pulls?state=all&base=release%2Fcanary&sort=updated&per_page=25&page=1", """
            [{"number":12,"title":"Update session","state":"open","draft":false,
              "base":{"ref":"release/canary","sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},
              "head":{"ref":"feature","sha":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}}]
            """);
        var result = github.pullRequests(access, repo, "release/canary", 1);
        assertEquals(12, result.getFirst().number());
        assertEquals("release/canary", result.getFirst().base().ref());
        remote.verify();
    }

    private void expectGet(String path, String json) {
        remote.expect(requestTo(API + path))
            .andExpect(method(HttpMethod.GET))
            .andExpect(header("Authorization", "Bearer fake-token"))
            .andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
    }
}
