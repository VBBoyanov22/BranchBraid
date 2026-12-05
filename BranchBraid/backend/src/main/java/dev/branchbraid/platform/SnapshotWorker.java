package dev.branchbraid.platform;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
class SnapshotWorker {
    private static final long MAX_FETCH_BYTES = 128L * 1024 * 1024;
    private static final long MAX_ARTIFACT_BYTES = 32L * 1024 * 1024;
    static final String PIPELINE = "polyglot-v4";
    private final Path script;
    private final String python;
    private final ObjectMapper json;

    SnapshotWorker(@Value("${branchbraid.indexing.script:../indexer/snapshot.py}") String script,
                   @Value("${branchbraid.indexing.python:python3}") String python, ObjectMapper json) {
        this.python = python;
        this.script = Path.of(script).toAbsolutePath().normalize();
        this.json = json;
    }

    String build(String fullName, String commit, GitHubClient.Access access, boolean publicSource, BooleanSupplier fetched,
                 Supplier<String> previous) {
        if (!fullName.matches("[A-Za-z0-9-]+/[A-Za-z0-9_.-]+")
                || fullName.endsWith("/.") || fullName.endsWith("/..") || !commit.matches("[0-9a-f]{40}")) {
            throw new IndexingFailure("The saved GitHub snapshot is invalid. Reconnect the repository.");
        }
        if (!Files.isRegularFile(script)) {
            throw new IndexingFailure("The Python indexer is unavailable on the server.");
        }

        Path temp = null;
        try {
            temp = Files.createTempDirectory("branchbraid-index-");
            Path repo = temp.resolve("repo.git");
            run(temp, List.of("git", "init", "--bare", "--template=", repo.toString()),
                Duration.ofSeconds(10), null, 0, "Could not initialize the Git snapshot.");
            run(temp, List.of("git", "--git-dir=" + repo, "fetch", "--quiet", "--depth=1", "--no-tags",
                    "--no-recurse-submodules", "--no-write-fetch-head",
                    "https://github.com/" + fullName + ".git", commit + ":refs/branchbraid/snapshot"),
                Duration.ofSeconds(75), access, MAX_FETCH_BYTES,
                "GitHub could not provide the pinned commit. Reconnect the repository and check Contents access.");
            if (!fetched.getAsBoolean()) {
                throw new IndexingFailure("The run was superseded by a newer snapshot.");
            }

            boolean includeSource = publicSource && access == null;
            return buildArtifact(repo, commit, includeSource, includeSource ? previous.get() : null);
        } catch (IOException failure) {
            throw new IndexingFailure("The indexer could not read or write its temporary files.");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IndexingFailure("The run was interrupted. Start indexing again.");
        } finally {
            if (temp != null) clear(temp);
        }
    }

    String buildArtifact(Path repo, String commit, boolean publicSource, String previous) throws IOException, InterruptedException {
        Path artifacts = Files.createDirectory(repo.resolveSibling("artifacts"));
        Path output = artifacts.resolve("snapshot.json");
        var command = new ArrayList<>(List.of(python, "-I", script.toString(), "--repo", repo.toString(),
                "--commit", commit, "--output", output.toString()));
        if (publicSource) {
            command.add("--public-source");
            if (previous != null) {
                Path cache = repo.resolveSibling("previous.json");
                Files.writeString(cache, previous);
                command.add("--previous");
                command.add(cache.toString());
            }
        }
        run(artifacts, command, Duration.ofSeconds(75), null, MAX_ARTIFACT_BYTES,
            "The Python worker could not index this snapshot. Check the repository size and retry.");
        if (Files.size(output) > MAX_ARTIFACT_BYTES) {
            throw new IndexingFailure("The generated index exceeds the size limit.");
        }
        String artifact = Files.readString(output);
        var parsed = json.readTree(artifact);
        if (!commit.equals(parsed.path("commit").asString()) || !parsed.path("counts").isObject()
                || !PIPELINE.equals(parsed.path("pipeline").asString())) {
            throw new IndexingFailure("The worker returned an invalid snapshot.");
        }
        return artifact;
    }

    private static void run(Path directory, List<String> command, Duration timeout, GitHubClient.Access access,
                            long sizeLimit, String failure) throws IOException, InterruptedException {
        var builder = new ProcessBuilder(command).directory(directory.toFile())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.clear();
        env.put("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
        env.put("HOME", directory.toString());
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_CONFIG_GLOBAL", "/dev/null");
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_CONFIG_COUNT", access == null ? "2" : "3");
        env.put("GIT_CONFIG_KEY_0", "http.followRedirects");
        env.put("GIT_CONFIG_VALUE_0", "false");
        env.put("GIT_CONFIG_KEY_1", "fetch.unpackLimit");
        env.put("GIT_CONFIG_VALUE_1", "1");
        if (access != null) {
            String basic = Base64.getEncoder().encodeToString(
                ("x-access-token:" + access.token()).getBytes(StandardCharsets.UTF_8));
            env.put("GIT_CONFIG_KEY_2", "http.https://github.com/.extraHeader");
            env.put("GIT_CONFIG_VALUE_2", "Authorization: Basic " + basic);
        }

        Process process = builder.start();
        try {
            process.getOutputStream().close();
            long deadline = System.nanoTime() + timeout.toNanos();
            Path monitored = command.getFirst().equals("git") ? directory.resolve("repo.git") : directory;
            while (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
                if (System.nanoTime() >= deadline) {
                    throw new IndexingFailure("Indexing timed out. Try running it again.");
                }
                checkSize(monitored, sizeLimit);
            }
            checkSize(monitored, sizeLimit);
            if (process.exitValue() != 0) throw new IndexingFailure(failure);
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
        }
    }

    private static void checkSize(Path path, long limit) throws IOException {
        if (limit == 0) return;
        try (var files = Files.walk(path)) {
            long bytes = 0;
            var iterator = files.filter(Files::isRegularFile).iterator();
            while (iterator.hasNext()) {
                try {
                    bytes += Files.size(iterator.next());
                } catch (java.nio.file.NoSuchFileException moved) {
                    continue;
                }
                if (bytes > limit) throw new IndexingFailure("This snapshot exceeds the indexing size limit.");
            }
        } catch (java.io.UncheckedIOException failure) {
            if (!(failure.getCause() instanceof java.nio.file.NoSuchFileException)) throw failure.getCause();
        }
    }

    private static void clear(Path directory) {
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
            // The dev host also clears unused scratch directories.
        }
    }

    static final class IndexingFailure extends RuntimeException {
        IndexingFailure(String message) {
            super(message);
        }
    }
}
