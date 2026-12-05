package dev.branchbraid.platform;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.List;
import java.util.function.IntFunction;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

@Component
class GitHubClient {
    private static final String AUTH_ORIGIN = "https://github.com";
    private static final String API_ORIGIN = "https://api.github.com";
    private static final int PAGE_SIZE = 100;
    private static final long MAX_SESSION_SECONDS = Duration.ofHours(8).toSeconds();

    private final RestClient http;
    private final String clientId;
    private final String clientSecret;
    private final String appSlug;
    private final URI callback;
    private final String publicClientId;
    private final String publicClientSecret;

    @Autowired
    GitHubClient(@Value("${branchbraid.github.client-id}") String clientId,
                 @Value("${branchbraid.github.client-secret}") String clientSecret,
                 @Value("${branchbraid.github.app-slug}") String appSlug,
                 @Value("${branchbraid.github.callback-url}") String callback,
                 @Value("${branchbraid.github.public-client-id:}") String publicClientId,
                 @Value("${branchbraid.github.public-client-secret:}") String publicClientSecret) {
        this(createHttp(), clientId, clientSecret, appSlug, callback, publicClientId, publicClientSecret);
    }

    GitHubClient(RestClient http, String clientId, String clientSecret, String appSlug, String callback,
                 String publicClientId, String publicClientSecret) {
        if (publicClientId.isBlank() != publicClientSecret.isBlank()) {
            throw new IllegalArgumentException("Public GitHub OAuth client requires both ID and secret");
        }
        this.publicClientId = publicClientId;
        this.publicClientSecret = publicClientSecret;
        this.http = http;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.appSlug = appSlug;
        this.callback = URI.create(callback);
    }

    boolean configured() {
        String host = callback.getHost();
        boolean local = "127.0.0.1".equals(host) || "localhost".equals(host);
        return !clientId.isBlank() && !clientSecret.isBlank() && appSlug.matches("[a-z0-9][a-z0-9-]*")
            && host != null && callback.getUserInfo() == null && callback.getQuery() == null
            && callback.getFragment() == null && "/v1/github/callback".equals(callback.getPath())
            && ("https".equals(callback.getScheme()) || (local && "http".equals(callback.getScheme())));
    }

    URI authorizationUrl(String state, String challenge) {
        if (!configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GitHub App is not configured");
        }
        return UriComponentsBuilder.fromUriString(AUTH_ORIGIN + "/login/oauth/authorize")
            .queryParam("client_id", clientId)
            .queryParam("redirect_uri", callback)
            .queryParam("state", state)
            .queryParam("code_challenge", challenge)
            .queryParam("code_challenge_method", "S256")
            .build().encode().toUri();
    }

    String installationUrl() {
        return configured() ? AUTH_ORIGIN + "/apps/" + appSlug + "/installations/new" : null;
    }

    Access exchange(String code, String verifier) {
        var body = new LinkedMultiValueMap<String, String>();
        body.add("client_id", clientId);
        body.add("client_secret", clientSecret);
        body.add("code", code);
        body.add("code_verifier", verifier);
        body.add("redirect_uri", callback.toString());
        Token token;
        try {
            token = http.post().uri(AUTH_ORIGIN + "/login/oauth/access_token")
                .accept(MediaType.APPLICATION_JSON)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(body).retrieve().body(Token.class);
        } catch (RestClientException error) {
            throw unavailable();
        }
        if (token == null || token.accessToken() == null || token.accessToken().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "GitHub authorization could not be completed");
        }
        var user = get("/user", token.accessToken()).body(Account.class);
        if (user == null || user.id() <= 0 || user.login() == null || user.login().isBlank()) {
            throw unavailable();
        }
        long seconds = token.expiresIn() == null ? MAX_SESSION_SECONDS
            : Math.min(MAX_SESSION_SECONDS, token.expiresIn());
        return new Access(user.id(), user.login(), token.accessToken(), Instant.now().plusSeconds(seconds));
    }

    String verifiedEmail(Access access) {
        List<Email> addresses = allPages(page -> get(page("/user/emails", page), access.token())
            .body(new ParameterizedTypeReference<List<Email>>() {}));
        return addresses.stream()
            .filter(address -> address.primary() && address.verified() && address.email() != null)
            .map(address -> AuthController.normalizeEmail(address.email()))
            .filter(AuthController::validEmail)
            .findFirst().orElse(null);
    }

    List<Repository> repositories(Access access) {
        List<Installation> installations = allPages(page -> {
            var result = get(page("/user/installations", page), access.token()).body(Installations.class);
            return result == null ? null : result.installations();
        });
        var unique = new LinkedHashMap<Long, Repository>();
        for (Installation installation : installations) {
            var repositories = allPages(page -> {
                var result = get(page("/user/installations/" + installation.id() + "/repositories", page),
                    access.token()).body(Repositories.class);
                return result == null ? null : result.repositories();
            });
            for (Repository repository : repositories) {
                unique.putIfAbsent(repository.id(), repository);
            }
        }
        return List.copyOf(unique.values());
    }

    Map<Long, String> visiblePrivateRepositoryNames(Access access, Set<Long> wanted) {
        var remaining = new HashSet<>(wanted);
        var visible = new LinkedHashMap<Long, String>();
        // One paginated inventory serves every saved branch. Retain only requested IDs.
        long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
        try {
            for (int page = 1; !remaining.isEmpty(); page++) {
                if (System.nanoTime() >= deadline) throw unavailable();
                var repos = get(page("/user/repos", page), access.token())
                    .body(new ParameterizedTypeReference<List<Repository>>() {});
                if (repos == null) throw unavailable();
                for (Repository repo : repos) {
                    if (remaining.remove(repo.id()) && repo.nonPublic() && repo.fullName() != null) {
                        visible.put(repo.id(), repo.fullName());
                    }
                }
                if (repos.size() < PAGE_SIZE) break;
            }
        } catch (RestClientException failure) {
            throw unavailable();
        }
        return visible;
    }

    boolean isPublic(Access access, Repository repository) {
        try {
            var path = UriComponentsBuilder.fromPath("/repos")
                .pathSegment(repository.owner().login(), repository.name()).build().encode().toUriString();
            var visibility = get(path, access.token()).body(RepositoryVisibility.class);
            return visibility != null && visibility.id() == repository.id() && !visibility.privateRepository()
                && "public".equals(visibility.visibility());
        } catch (RestClientException failure) {
            throw unavailable();
        }
    }

    Repository repository(Access access, Repository selected) {
        return repository(access, selected.id(), selected.fullName());
    }

    Repository repository(Access access, long repositoryId, String fullName) {
        var latest = repositoryByName(access, fullName);
        if (latest.id() != repositoryId) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Refresh GitHub repository access");
        }
        return latest;
    }

    Repository repositoryByName(Access access, String fullName) {
        try {
            var names = fullName.split("/", -1);
            if (names.length != 2 || !names[0].matches("[A-Za-z0-9-]{1,39}")
                    || !names[1].matches("[A-Za-z0-9_.-]{1,100}")
                    || names[1].equals(".") || names[1].equals("..")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter a GitHub repository as owner/name");
            }
            var path = UriComponentsBuilder.fromPath("/repos")
                .pathSegment(names[0], names[1]).build().encode().toUriString();
            var latest = get(path, access == null ? null : access.token()).body(Repository.class);
            if (latest == null || latest.id() <= 0 || latest.visibility() == null
                    || !fullName.equalsIgnoreCase(latest.fullName()) || latest.owner() == null
                    || !names[0].equalsIgnoreCase(latest.owner().login())
                    || !names[1].equalsIgnoreCase(latest.name()) || (access == null && latest.nonPublic())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Refresh GitHub repository access");
            }
            return latest;
        } catch (RestClientException failure) {
            throw unavailable();
        }
    }

    String branchCommit(Access access, Repository repository, String branch) {
        try {
            var path = UriComponentsBuilder.fromPath("/repos")
                .pathSegment(repository.owner().login(), repository.name(), "branches", branch)
                .build().encode().toUriString();
            var head = get(path, access == null ? null : access.token()).body(BranchHead.class);
            if (head == null || !branch.equals(head.name()) || head.commit() == null
                    || head.commit().sha() == null || !head.commit().sha().matches("[0-9a-f]{40}")) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Refresh the branch list and try again");
            }
            return head.commit().sha();
        } catch (RestClientException failure) {
            throw unavailable();
        }
    }

    List<String> branches(Access access, Repository repository) {
        var path = UriComponentsBuilder.fromPath("/repos")
            .pathSegment(repository.owner().login(), repository.name(), "branches").build().encode().toUriString();
        List<Branch> branches = allPages(page -> get(page(path, page), access == null ? null : access.token())
            .body(new ParameterizedTypeReference<List<Branch>>() {}));
        return branches.stream().map(Branch::name).toList();
    }

    List<BranchHead> branchHeads(Access access, Repository repository) {
        var path = UriComponentsBuilder.fromPath("/repos")
            .pathSegment(repository.owner().login(), repository.name(), "branches").build().encode().toUriString();
        List<BranchHead> heads = allPages(page -> get(page(path, page), access == null ? null : access.token())
            .body(new ParameterizedTypeReference<List<BranchHead>>() {}));
        if (heads.stream().anyMatch(head -> head.name() == null || head.name().isBlank()
                || head.commit() == null || head.commit().sha() == null || !head.commit().sha().matches("[0-9a-f]{40}"))) {
            throw unavailable();
        }
        return heads;
    }

    List<HistoryCommit> history(Access access, Repository repository, String commit, int limit) {
        String path = UriComponentsBuilder.fromPath("/repos")
            .pathSegment(repository.owner().login(), repository.name(), "commits")
            .queryParam("sha", commit).queryParam("per_page", limit).build().encode().toUriString();
        return read(path, access, new ParameterizedTypeReference<List<HistoryCommit>>() {});
    }

    List<PullFile> commitFiles(Access access, Repository repository, String commit) {
        if (commit == null || !commit.matches("[0-9a-f]{40}")) throw unavailable();
        String path = UriComponentsBuilder.fromPath("/repos")
            .pathSegment(repository.owner().login(), repository.name(), "commits", commit)
            .queryParam("per_page", 81).build().encode().toUriString();
        var result = read(path, access, new ParameterizedTypeReference<CommitFiles>() {});
        if (result.files() == null) throw unavailable();
        return result.files();
    }

    record HistoryCommit(String sha, List<Commit> parents) {}
    private record CommitFiles(List<PullFile> files) {}

    List<PullListItem> pullRequests(Access access, Repository repository, String branch, int page) {
        String path = UriComponentsBuilder.fromPath(pullsPath(repository))
            .queryParam("state", "all").queryParam("base", "{branch}")
            .queryParam("sort", "updated").queryParam("per_page", 25).queryParam("page", page)
            .encode().buildAndExpand(branch).toUriString();
        return read(path, access, new ParameterizedTypeReference<List<PullListItem>>() {});
    }

    PullRequest pullRequest(Access access, Repository repository, int number) {
        return read(pullsPath(repository) + "/" + number, access, new ParameterizedTypeReference<PullRequest>() {});
    }

    List<PullFile> pullFiles(Access access, Repository repository, int number) {
        String path = pullsPath(repository) + "/" + number + "/files";
        var files = new ArrayList<PullFile>();
        for (int index = 1; index <= 3; index++) {
            var batch = read(page(path, index), access, new ParameterizedTypeReference<List<PullFile>>() {});
            files.addAll(batch);
            if (batch.size() < PAGE_SIZE) break;
        }
        return files;
    }

    String checkStatus(Access access, Repository repository, String sha) {
        String path = UriComponentsBuilder.fromPath("/repos")
            .pathSegment(repository.owner().login(), repository.name(), "commits", sha, "check-runs")
            .queryParam("per_page", 100).build().encode().toUriString();
        try {
            var response = read(path, access, new ParameterizedTypeReference<Checks>() {});
            var runs = response.checkRuns();
            if (runs == null || runs.isEmpty()) return "unavailable";
            if (runs.stream().anyMatch(run -> List.of("failure", "timed_out", "cancelled", "action_required", "startup_failure", "stale")
                    .contains(run.conclusion() == null ? "" : run.conclusion()))) return "failed";
            if (runs.stream().anyMatch(run -> !"completed".equals(run.status()))) return "pending";
            if (response.totalCount() > runs.size()) return "unavailable";
            return runs.stream().anyMatch(run -> "success".equals(run.conclusion()))
                && runs.stream().allMatch(run -> "success".equals(run.conclusion())
                    || "skipped".equals(run.conclusion()) || "neutral".equals(run.conclusion()))
                ? "passed" : "unavailable";
        } catch (ResponseStatusException failure) {
            if (failure.getStatusCode().value() == 401) throw failure;
            return "unavailable";
        }
    }

    private static String pullsPath(Repository repository) {
        return UriComponentsBuilder.fromPath("/repos")
            .pathSegment(repository.owner().login(), repository.name(), "pulls").build().encode().toUriString();
    }

    private <T> T read(String path, Access access, ParameterizedTypeReference<T> type) {
        try {
            T result = get(path, access == null ? null : access.token()).body(type);
            if (result == null) throw unavailable();
            return result;
        } catch (RestClientException failure) {
            throw unavailable();
        }
    }

    record PullListItem(int number, String title, String state, boolean draft, PullRef base) {}
    record PullRequest(int number, String title, String state, boolean draft, PullRef base, PullRef head,
                       @JsonProperty("changed_files") int changedFiles) {}
    record PullRef(String ref, String sha) {}
    record PullFile(@JsonProperty("filename") String path, @JsonProperty("previous_filename") String previousPath,
                    String status, int additions, int deletions, String patch) {}
    private record Checks(@JsonProperty("total_count") int totalCount, @JsonProperty("check_runs") List<CheckRun> checkRuns) {}
    private record CheckRun(String status, String conclusion) {}

    private RestClient.ResponseSpec get(String path, String token) {
        return http.get().uri(URI.create(API_ORIGIN + path))
            .headers(headers -> {
                if (token != null) {
                    headers.setBearerAuth(token);
                } else if (!publicClientId.isBlank()) {
                    headers.setBasicAuth(publicClientId, publicClientSecret);
                }
            })
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2026-03-10")
            .retrieve()
            .onStatus(status -> status.isError(), (request, response) -> {
                int status = response.getStatusCode().value();
                if (status == 401) {
                    if (token == null) throw unavailable();
                    throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Reconnect GitHub");
                }
                if (status == 429 || (status == 403 && "0".equals(response.getHeaders().getFirst("X-RateLimit-Remaining")))) {
                    throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "GitHub rate limit reached");
                }
                if (status == 403 || status == 404) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "GitHub access is unavailable");
                }
                throw unavailable();
            });
    }

    private static <T> List<T> allPages(IntFunction<List<T>> fetch) {
        var items = new ArrayList<T>();
        try {
            for (int page = 1; ; page++) {
                List<T> response = fetch.apply(page);
                if (response == null) {
                    throw unavailable();
                }
                items.addAll(response);
                if (response.size() < PAGE_SIZE) {
                    return items;
                }
            }
        } catch (RestClientException error) {
            throw unavailable();
        }
    }

    private static String page(String path, int page) {
        return path + "?per_page=" + PAGE_SIZE + "&page=" + page;
    }

    private static RestClient createHttp() {
        var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(4)).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(6));
        return RestClient.builder().requestFactory(factory).build();
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "GitHub is temporarily unavailable");
    }

    record Access(long userId, String login, String token, Instant expiresAt) {}
    record Token(@JsonProperty("access_token") String accessToken, @JsonProperty("expires_in") Long expiresIn) {}
    record Account(long id, String login) {}
    record Email(String email, boolean primary, boolean verified) {}
    record Installation(long id) {}
    record Installations(List<Installation> installations) {}
    record Repositories(List<Repository> repositories) {}
    record Branch(String name) {}
    record Repository(long id, String name, Account owner,
                      @JsonProperty("full_name") String fullName,
                      @JsonProperty("private") boolean privateRepository,
                      @JsonProperty("default_branch") String defaultBranch, String visibility) {
        boolean nonPublic() {
            return privateRepository || (visibility != null && !"public".equals(visibility));
        }
    }

    record BranchHead(String name, Commit commit) {}
    record Commit(String sha) {}

    private record RepositoryVisibility(long id, @JsonProperty("private") boolean privateRepository, String visibility) {}
}
