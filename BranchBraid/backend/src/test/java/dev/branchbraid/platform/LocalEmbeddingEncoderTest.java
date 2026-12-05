package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class LocalEmbeddingEncoderTest {
    @TempDir Path directory;

    private LocalEmbeddingEncoder encoder(Duration deadline) throws Exception {
        Files.createFile(directory.resolve("model.onnx"));
        Files.createFile(directory.resolve("tokenizer.json"));
        var script = Path.of(getClass().getResource("/embedding-fixture/worker.py").toURI());
        return new LocalEmbeddingEncoder("python3", script.toString(), directory.toString(), new ObjectMapper(), deadline);
    }

    @Test
    void profileHandshakeSharesTheProcessAndRecoversOneCrashedRequest() throws Exception {
        try (var encoder = encoder(Duration.ofSeconds(5))) {
            String profile = encoder.profileId();
            assertEquals(profile, encoder.encode("query", List.of("normal")).profile());
            assertEquals(profile, encoder.profileId());
            assertEquals(1, Files.readAllLines(directory.resolve("starts")).size());
            assertEquals(profile, encoder.encode("query", List.of("crash-once")).profile());
            assertEquals(2, Files.readAllLines(directory.resolve("starts")).size());
            assertEquals(503, assertThrows(ResponseStatusException.class,
                () -> encoder.encode("query", List.of("crash-always"))).getStatusCode().value());
            assertEquals(3, Files.readAllLines(directory.resolve("starts")).size());
            Files.createFile(directory.resolve("swap-profile"));
            assertEquals(409, assertThrows(ResponseStatusException.class, encoder::profileId).getStatusCode().value());
            Files.delete(directory.resolve("swap-profile"));
            assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> encoder.encode("query", List.of("normal"))).getStatusCode().value());
        }
    }

    @Test
    void rejectsOverlapKillsTimedOutWorkerAndStopsOnShutdown() throws Exception {
        var encoder = encoder(Duration.ofSeconds(2));
        try (encoder) {
            encoder.profileId();
            var stalled = CompletableFuture.supplyAsync(() -> assertThrows(ResponseStatusException.class,
                () -> encoder.encode("query", List.of("block"))));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (!Files.exists(directory.resolve("blocked")) && System.nanoTime() < until) Thread.sleep(5);
            assertTrue(Files.exists(directory.resolve("blocked")));
            assertEquals(429, assertThrows(ResponseStatusException.class, encoder::profileId).getStatusCode().value());
            assertEquals(503, stalled.get(3, TimeUnit.SECONDS).getStatusCode().value());
            encoder.profileId();
            assertEquals(2, Files.readAllLines(directory.resolve("starts")).size());
        }
        long pid = Long.parseLong(Files.readAllLines(directory.resolve("starts")).getLast());
        ProcessHandle.of(pid).ifPresent(process -> process.onExit().orTimeout(3, TimeUnit.SECONDS).join());
        assertEquals(503, assertThrows(ResponseStatusException.class, encoder::profileId).getStatusCode().value());
    }
}
