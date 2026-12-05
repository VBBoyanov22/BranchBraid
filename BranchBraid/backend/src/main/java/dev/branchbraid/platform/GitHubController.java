package dev.branchbraid.platform;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/v1/github")
class GitHubController {
    private static final String PENDING = "branchbraid.github.pending";
    private static final String ATTEMPT = "branchbraid.github.attempt";
    private static final String CONNECTED = "branchbraid.github.connected";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder URL_BASE64 = Base64.getUrlEncoder().withoutPadding();
    private final GitHubClient github;
    private final GitHubAccounts accounts;
    private final AccountBilling billing;
    private final RepositoryConnections connections;
    private final RepositoryIndexing indexing;
    private final RepositoryBranchIndexing branchIndexing;
    private final ChangeReviews reviews;
    private final RepositoryHistory history;
    private final HttpSessionSecurityContextRepository contexts = new HttpSessionSecurityContextRepository();
    private final HttpSessionCsrfTokenRepository csrfTokens = new HttpSessionCsrfTokenRepository();

    GitHubController(GitHubClient github, GitHubAccounts accounts, AccountBilling billing, RepositoryConnections connections,
                     RepositoryIndexing indexing, RepositoryBranchIndexing branchIndexing, ChangeReviews reviews, RepositoryHistory history) {
        this.github = github;
        this.accounts = accounts;
        this.billing = billing;
        this.connections = connections;
        this.indexing = indexing;
        this.branchIndexing = branchIndexing;
        this.reviews = reviews;
        this.history = history;
    }

    @GetMapping("/connection")
    ConnectionStatus connection(Principal principal, HttpSession session) {
        Connected connection = activeConnection(principal, session);
        return new ConnectionStatus(github.configured(), connection == null ? null : connection.access.login(),
            github.installationUrl(), billing.privateAccess(principal.getName()));
    }

    @PostMapping("/authorize")
    Authorization authorize(Principal principal, HttpSession session) {
        return begin(principal.getName(), Flow.REPOSITORIES, session);
    }

    @PostMapping("/sign-in")
    Authorization signIn(Principal principal, HttpSession session,
                         @RequestParam(defaultValue = "false") boolean registering) {
        if (principal != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Already signed in");
        }
        return begin(null, registering ? Flow.REGISTER : Flow.SIGN_IN, session);
    }

    @PostMapping("/link")
    Authorization link(Principal principal, HttpSession session) {
        return begin(principal.getName(), Flow.LINK, session);
    }

    private Authorization begin(String owner, Flow flow, HttpSession session) {
        String state = randomToken();
        String verifier = randomToken();
        URI url = github.authorizationUrl(state, sha256(verifier));
        synchronized (session) {
            session.setAttribute(PENDING, new Pending(owner, flow, state, verifier,
                Instant.now().plus(Duration.ofMinutes(10))));
            session.setAttribute(ATTEMPT, state);
        }
        return new Authorization(url);
    }

    @GetMapping("/callback")
    ResponseEntity<Void> callback(Principal principal, HttpSession session,
                                  HttpServletRequest request, HttpServletResponse response,
                                  @RequestParam(required = false) String state,
                                  @RequestParam(required = false) String code,
                                  @RequestParam(required = false) String error) {
        Pending pending;
        synchronized (session) {
            pending = (Pending) session.getAttribute(PENDING);
            if (pending == null || state == null || !secureEquals(pending.state(), state)) {
                return redirect(principal == null ? Flow.SIGN_IN : Flow.REPOSITORIES, "error");
            }
            session.removeAttribute(PENDING);
            String owner = principal == null ? null : principal.getName();
            if (!Objects.equals(pending.owner(), owner) || !pending.expiresAt().isAfter(Instant.now())) {
                session.removeAttribute(ATTEMPT);
                return redirect(pending.flow(), "error");
            }
        }
        if (error != null || code == null || code.isBlank()) {
            return redirect(pending.flow(), "cancelled");
        }
        try {
            var access = github.exchange(code, pending.verifier());
            synchronized (session) {
                var current = (SecurityContext) session.getAttribute(
                    HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
                String currentOwner = current == null ? null : current.getAuthentication().getName();
                if (!state.equals(session.getAttribute(ATTEMPT))
                        || !Objects.equals(pending.owner(), currentOwner)) {
                    return redirect(pending.flow(), "error");
                }
                session.removeAttribute(ATTEMPT);
                if (pending.flow() == Flow.LINK) {
                    if (!accounts.link(pending.owner(), access.userId())) {
                        return redirect(Flow.LINK, "link-conflict");
                    }
                    session.setAttribute(CONNECTED, new Connected(pending.owner(), access));
                    return redirect(Flow.LINK, "linked");
                }
                if (pending.flow() == Flow.REPOSITORIES) {
                    session.setAttribute(CONNECTED, new Connected(pending.owner(), access));
                    return redirect(Flow.REPOSITORIES, "connected");
                }
                return completeSignIn(pending.flow(), access, request, response, session);
            }
        } catch (ResponseStatusException | RestClientException failure) {
            return redirect(pending.flow(), "error");
        }
    }

    private ResponseEntity<Void> completeSignIn(Flow flow, GitHubClient.Access access,
                                                HttpServletRequest request, HttpServletResponse response,
                                                HttpSession session) {
        String owner = accounts.find(access.userId()).orElse(null);
        if (owner == null) {
            String email;
            try {
                email = github.verifiedEmail(access);
            } catch (ResponseStatusException failure) {
                if (failure.getStatusCode().value() == 403) {
                    return redirect(flow, "email-permission");
                }
                throw failure;
            }
            if (email == null) {
                return redirect(flow, "email-required");
            }
            owner = accounts.create(access.userId(), email).orElse(null);
            if (owner == null) {
                return redirect(flow, "account-exists");
            }
        }

        request.changeSessionId();
        csrfTokens.saveToken(null, request, response);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(owner, null,
            AuthorityUtils.createAuthorityList("ROLE_USER")));
        contexts.saveContext(context, request, response);
        session.setAttribute(CONNECTED, new Connected(owner, access));
        return redirect("/workspace");
    }

    @GetMapping("/repositories")
    List<RepositoryView> repositories(Principal principal, HttpSession session) {
        Connected connection = requireConnection(principal, session);
        var repositories = request(session, connection, () -> github.repositories(connection.access));
        if (!billing.privateAccess(principal.getName())) {
            repositories = repositories.stream().filter(repo -> !repo.nonPublic()).toList();
        }
        connection.allowed = repositories.stream().collect(
            Collectors.toUnmodifiableMap(GitHubClient.Repository::id, repo -> repo));
        return repositories.stream().map(repo -> new RepositoryView(Long.toString(repo.id()), repo.fullName(),
            repo.nonPublic(), repo.defaultBranch())).toList();
    }

    @GetMapping("/repositories/{repositoryId}/branches")
    List<String> branches(Principal principal, HttpSession session, @PathVariable long repositoryId) {
        Connected connection = requireConnection(principal, session);
        var repo = connection.allowed.get(repositoryId);
        if (repo == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Repository is outside this connection");
        }
        if (!billing.privateAccess(principal.getName())
                && (repo.nonPublic() || !request(session, connection, () -> github.isPublic(connection.access, repo)))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Private repositories require an active trial or subscription");
        }
        return request(session, connection, () -> github.branches(connection.access, repo));
    }

    @GetMapping("/repository-by-name")
    ResponseEntity<RepositoryView> repositoryByName(Principal principal, HttpSession session,
                                                   @RequestParam String name) {
        var scope = namedRepository(principal, session, name);
        var repo = scope.repository();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            new RepositoryView(Long.toString(repo.id()), repo.fullName(), repo.nonPublic(), repo.defaultBranch()));
    }

    @GetMapping("/repository-by-name/branches")
    ResponseEntity<List<String>> namedRepositoryBranches(Principal principal, HttpSession session,
                                                          @RequestParam String name) {
        var scope = namedRepository(principal, session, name);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            request(session, scope.connection(), () -> github.branches(scope.access(), scope.repository())));
    }

    @PostMapping("/repository-by-name/connect")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void connectNamedRepository(Principal principal, HttpSession session, @RequestParam String name,
                                @RequestParam long repositoryId, @RequestParam String branch) {
        validateBranch(branch);
        var scope = namedRepository(principal, session, name);
        var repo = scope.repository();
        if (repo.id() != repositoryId) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The repository changed. Look it up again.");
        }
        long observation = connections.beginObservation();
        String commit = request(session, scope.connection(), () -> github.branchCommit(scope.access(), repo, branch));
        requirePrivateAccess(principal.getName(), repo);
        saveObserved(principal.getName(), repo, branch, commit, observation);
    }

    private NamedRepository namedRepository(Principal principal, HttpSession session, String name) {
        var connection = activeConnection(principal, session);
        if (connection != null) {
            GitHubClient.Repository repo = null;
            try {
                repo = request(session, connection, () -> github.repositoryByName(connection.access, name));
            } catch (ResponseStatusException failure) {
                int status = failure.getStatusCode().value();
                if (status != 401 && status != 403) throw failure;
            }
            if (repo != null) {
                requirePrivateAccess(principal.getName(), repo);
                return new NamedRepository(repo, connection, connection.access);
            }
        }
        return new NamedRepository(github.repositoryByName(null, name), null, null);
    }

    private record NamedRepository(GitHubClient.Repository repository, Connected connection, GitHubClient.Access access) {}

    private void saveObserved(String email, GitHubClient.Repository repo, String branch, String commit, long observation) {
        if (connections.save(email, repo, branch, commit, observation) == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The connection changed. Refresh the branch and retry.");
        }
    }

    static void validateBranch(String branch) {
        if (branch.isBlank() || branch.length() > 255 || branch.contains("..")
                || branch.equals(".") || branch.chars().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid branch");
        }
    }

    @DeleteMapping("/connections/{repositoryId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeConnection(Principal principal, @PathVariable long repositoryId) {
        connections.remove(principal.getName(), repositoryId);
    }

    @GetMapping("/connections")
    List<RepositoryConnections.Connection> savedConnections(Principal principal, HttpSession session) {
        String email = principal.getName();
        var connection = activeConnection(principal, session);
        var saved = connections.list(email, connection != null && billing.privateAccess(email));
        var privateIds = saved.stream().filter(RepositoryConnections.Connection::privateRepository)
            .map(row -> Long.parseLong(row.repositoryId())).collect(Collectors.toSet());
        if (privateIds.isEmpty()) return saved;
        Map<Long, String> visible;
        try {
            visible = request(session, connection, () -> github.visiblePrivateRepositoryNames(connection.access, privateIds));
        } catch (ResponseStatusException denied) {
            int code = denied.getStatusCode().value();
            if (code != 401 && code != 403) throw denied;
            return saved.stream().filter(row -> !row.privateRepository()).toList();
        }
        return saved.stream().filter(row -> !row.privateRepository() ||
            row.fullName().equalsIgnoreCase(visible.get(Long.parseLong(row.repositoryId())))).toList();
    }

    @PostMapping("/repositories/{repositoryId}/connect")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void connect(Principal principal, HttpSession session, @PathVariable long repositoryId,
                 @RequestParam String branch) {
        validateBranch(branch);

        Connected connection = requireConnection(principal, session);
        var selected = connection.allowed.get(repositoryId);
        if (selected == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Repository is outside this connection");
        }
        var repository = request(session, connection, () -> github.repository(connection.access, selected));
        String email = principal.getName();
        requirePrivateAccess(email, repository);
        long observation = connections.beginObservation();
        String commit = request(session, connection, () -> github.branchCommit(connection.access, repository, branch));
        requirePrivateAccess(email, repository);
        saveObserved(email, repository, branch, commit, observation);
    }

    @GetMapping("/repositories/{repositoryId}/indexing")
    ResponseEntity<RepositoryIndexing.Status> indexing(Principal principal, HttpSession session,
            @PathVariable long repositoryId, @RequestParam String branch) {
        var connection = activeConnection(principal, session);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(indexing.status(principal.getName(), repositoryId, branch, connection == null ? null : connection.access));
    }

    @PostMapping("/repositories/{repositoryId}/indexing")
    ResponseEntity<RepositoryIndexing.Status> startIndexing(Principal principal, HttpSession session,
            @PathVariable long repositoryId, @RequestParam String branch) {
        var connection = activeConnection(principal, session);
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
            .body(indexing.start(principal.getName(), repositoryId, branch,
                connection == null ? null : connection.access));
    }

    @GetMapping("/repositories/{repositoryId}/indexing/branches")
    ResponseEntity<RepositoryBranchIndexing.Report> branchIndexing(Principal principal, HttpSession session,
            @PathVariable long repositoryId, @RequestParam String branch) {
        var connection = activeConnection(principal, session);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            branchIndexing.status(principal.getName(), repositoryId, branch, connection == null ? null : connection.access));
    }

    @PostMapping("/repositories/{repositoryId}/indexing/branches")
    ResponseEntity<RepositoryBranchIndexing.Report> startBranchIndexing(Principal principal, HttpSession session,
            @PathVariable long repositoryId, @RequestParam String branch) {
        var connection = activeConnection(principal, session);
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(
            branchIndexing.start(principal.getName(), repositoryId, branch, connection == null ? null : connection.access));
    }

    @GetMapping("/repositories/{repositoryId}/map")
    ResponseEntity<String> repositoryMap(Principal principal, HttpSession session,
            @PathVariable long repositoryId, @RequestParam String branch, @RequestParam String commit,
            @RequestParam(defaultValue = "") String query, @RequestParam(defaultValue = "0") int offset,
            @RequestParam(required = false) String file) {
        var connection = activeConnection(principal, session);
        var payload = indexing.repositoryMap(principal.getName(), repositoryId, branch, commit, query, offset, file,
            connection == null ? null : connection.access);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(payload);
    }

    @GetMapping("/repositories/{repositoryId}/code-search")
    ResponseEntity<RepositorySearch.Results> codeSearch(Principal principal, HttpSession session,
            @PathVariable long repositoryId, @RequestParam String branch, @RequestParam String commit,
            @RequestParam(defaultValue = "") String query, @RequestParam(defaultValue = "") String language,
            @RequestParam(defaultValue = "ALL") RepositorySearch.Scope scope,
            @RequestParam(defaultValue = "0") int offset) {
        var connection = activeConnection(principal, session);
        var results = request(session, connection, () -> indexing.search(principal.getName(), repositoryId,
            branch, commit, query, language, scope, offset, connection == null ? null : connection.access));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(results);
    }

    @GetMapping("/repositories/{repositoryId}/map/impact")
    ResponseEntity<RepositoryImpact.Report> repositoryImpact(Principal principal, HttpSession session,
            @PathVariable long repositoryId, @RequestParam String branch, @RequestParam String commit,
            @RequestParam(required = false) String file) {
        var connection = activeConnection(principal, session);
        var report = request(session, connection, () -> indexing.impact(principal.getName(), repositoryId,
            branch, commit, file, connection == null ? null : connection.access));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(report);
    }

    @GetMapping("/repositories/{repositoryId}/evaluation")
    ResponseEntity<RepositoryHistory.Evaluation> evaluation(Principal principal, HttpSession session,
            @PathVariable long repositoryId, @RequestParam String branch, @RequestParam String commit) {
        var connection = activeConnection(principal, session);
        var revisions = request(session, connection, () -> history.revisions(principal.getName(), repositoryId,
            branch, commit, connection == null ? null : connection.access));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(RepositoryHistory.evaluate(revisions));
    }

    @GetMapping("/repositories/{repositoryId}/hotspots")
    ResponseEntity<RepositoryHistory.Hotspots> hotspots(Principal principal, HttpSession session,
            @PathVariable long repositoryId, @RequestParam String branch, @RequestParam String commit) {
        var connection = activeConnection(principal, session);
        var revisions = request(session, connection, () -> history.revisions(principal.getName(), repositoryId,
            branch, commit, connection == null ? null : connection.access));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(RepositoryHistory.hotspots(revisions));
    }

    @GetMapping("/repositories/{repositoryId}/pull-requests")
    ResponseEntity<ChangeReviews.PullPage> pullRequests(Principal principal, HttpSession session,
            @PathVariable long repositoryId, @RequestParam String branch, @RequestParam(defaultValue = "1") int page) {
        var connection = activeConnection(principal, session);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(reviewRequest(session, connection,
            () -> reviews.list(principal.getName(), repositoryId, branch, page, connection == null ? null : connection.access)));
    }

    @GetMapping("/repositories/{repositoryId}/pull-requests/{number}")
    ResponseEntity<ChangeReviews.Report> changeReview(Principal principal, HttpSession session,
            @PathVariable long repositoryId, @PathVariable int number, @RequestParam String branch) {
        var connection = activeConnection(principal, session);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(reviewRequest(session, connection,
            () -> reviews.review(principal.getName(), repositoryId, branch, number, connection == null ? null : connection.access)));
    }

    private static <T> T reviewRequest(HttpSession session, Connected connection, Supplier<T> action) {
        try {
            return request(session, connection, action);
        } catch (ResponseStatusException failure) {
            if (failure.getStatusCode().value() == 401) {
                throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "Reconnect GitHub to review this repository");
            }
            throw failure;
        }
    }

    private void requirePrivateAccess(String email, GitHubClient.Repository repository) {
        if (repository.nonPublic() && !billing.privateAccess(email)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Private repositories require an active trial or subscription");
        }
    }

    private static <T> T request(HttpSession session, Connected connection, Supplier<T> request) {
        try {
            return request.get();
        } catch (ResponseStatusException failure) {
            if (failure.getStatusCode().value() == 401) {
                synchronized (session) {
                    if (session.getAttribute(CONNECTED) == connection) {
                        session.removeAttribute(CONNECTED);
                    }
                }
            }
            throw failure;
        }
    }

    private static Connected requireConnection(Principal principal, HttpSession session) {
        Connected connection = activeConnection(principal, session);
        if (connection == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Connect GitHub first");
        }
        return connection;
    }

    static GitHubClient.Access sessionAccess(Principal principal, HttpSession session) {
        Connected connection = activeConnection(principal, session);
        return connection == null ? null : connection.access;
    }

    private static Connected activeConnection(Principal principal, HttpSession session) {
        var connection = (Connected) session.getAttribute(CONNECTED);
        return connection != null && connection.owner.equals(principal.getName())
            && connection.access.expiresAt().isAfter(Instant.now()) ? connection : null;
    }

    private static ResponseEntity<Void> redirect(Flow flow, String outcome) {
        return redirect(flow.page + "?github=" + outcome);
    }

    private static ResponseEntity<Void> redirect(String path) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
            .location(URI.create(path))
            .cacheControl(CacheControl.noStore())
            .header("Referrer-Policy", "no-referrer")
            .build();
    }

    private static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return URL_BASE64.encodeToString(bytes);
    }

    private static String sha256(String verifier) {
        try {
            return URL_BASE64.encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static boolean secureEquals(String expected, String provided) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), provided.getBytes(StandardCharsets.UTF_8));
    }

    record ConnectionStatus(boolean configured, String login, String installationUrl, boolean privateAccess) {}
    record Authorization(URI url) {}
    record RepositoryView(String id, String fullName, boolean privateRepository, String defaultBranch) {}
    private enum Flow {
        REPOSITORIES("/connect-repository"), SIGN_IN("/login"), REGISTER("/register"), LINK("/account");

        private final String page;

        Flow(String page) {
            this.page = page;
        }
    }

    private record Pending(String owner, Flow flow, String state, String verifier, Instant expiresAt) {}

    private static final class Connected {
        private final String owner;
        private final GitHubClient.Access access;
        private volatile Map<Long, GitHubClient.Repository> allowed = Map.of();

        private Connected(String owner, GitHubClient.Access access) {
            this.owner = owner;
            this.access = access;
        }
    }
}
