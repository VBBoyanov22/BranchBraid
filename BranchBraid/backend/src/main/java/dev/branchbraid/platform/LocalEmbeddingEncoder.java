package dev.branchbraid.platform;

import jakarta.annotation.PreDestroy;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "branchbraid.semantic.enabled", havingValue = "true")
class LocalEmbeddingEncoder implements AutoCloseable {
    private final String python;
    private final Path script, model;
    private final ObjectMapper json;
    private final long timeoutNanos;
    private final Semaphore capacity = new Semaphore(1);
    private final ExecutorService io = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("embedding-stdio").factory());
    private Process worker;
    private boolean closed;
    // Accessed only by the caller holding capacity. A restart of the interpreter cannot switch profiles silently.
    private String expectedProfile;
    private boolean profileChanged;

    @Autowired
    LocalEmbeddingEncoder(@Value("${branchbraid.semantic.python:python3}") String python,
            @Value("${branchbraid.semantic.script:../embeddings/encode.py}") String script,
            @Value("${branchbraid.semantic.model}") String model, ObjectMapper json) {
        this(python, script, model, json, Duration.ofSeconds(90));
    }

    LocalEmbeddingEncoder(String python, String script, String model, ObjectMapper json, Duration timeout) {
        this.python = python;
        this.script = Path.of(script).toAbsolutePath();
        this.model = Path.of(model).toAbsolutePath();
        this.json = json;
        this.timeoutNanos = timeout.toNanos();
        if (model.isBlank() || !Files.isRegularFile(this.script) || !Files.isRegularFile(this.model.resolve("model.onnx"))
                || !Files.isRegularFile(this.model.resolve("tokenizer.json"))) {
            throw new IllegalArgumentException("Configure an embedding encoder script and local model directory");
        }
    }

    record Output(String profile, List<float[]> vectors, boolean truncated) {}
    private record Reply(Output result, String profile, String error) {}

    String profileId() {
        return request("profile", List.of()).profile();
    }

    Output encode(String mode, List<String> texts) {
        return request(mode, texts).result();
    }

    private Reply request(String mode, List<String> texts) {
        if (!capacity.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Local encoder is busy");
        try {
            if (profileChanged) throw changed();
            byte[] request = json.writeValueAsBytes(Map.of("mode", mode, "texts", texts));
            if (request.length > 4 * 1024 * 1024) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
            long deadline = System.nanoTime() + timeoutNanos;
            for (int attempt = 0; attempt < 2; attempt++) {
                Process child = worker();
                try {
                    var data = io.submit(() -> exchange(child, request));
                    var reply = json.readValue(data.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS), Reply.class);
                    if (reply == null) throw unavailable();
                    if ("profile_changed".equals(reply.error())) throw changed();
                    if (reply.error() != null) throw unavailable();
                    String received = reply.profile();
                    if (!mode.equals("profile")) {
                        if (reply.result() == null) throw unavailable();
                        validate(reply.result(), texts.size());
                        received = reply.result().profile();
                    }
                    if (received == null || !received.matches("e5-onnx-[a-f0-9]{64}")) throw unavailable();
                    if (expectedProfile != null && !expectedProfile.equals(received)) throw changed();
                    expectedProfile = received;
                    return reply;
                } catch (ExecutionException failed) {
                    discard(child);
                    if (!(failed.getCause() instanceof IOException) || attempt == 1 || System.nanoTime() >= deadline) throw unavailable();
                } catch (RejectedExecutionException | JacksonException malformedOrStopped) {
                    discard(child);
                    throw unavailable();
                } catch (TimeoutException expired) {
                    discard(child);
                    throw unavailable();
                } catch (InterruptedException stopped) {
                    discard(child);
                    Thread.currentThread().interrupt();
                    throw unavailable();
                }
            }
            throw unavailable();
        } finally {
            capacity.release();
        }
    }

    private static byte[] exchange(Process child, byte[] request) throws IOException {
        var out = new DataOutputStream(child.getOutputStream());
        out.writeInt(request.length);
        out.write(request);
        out.flush();
        var in = new DataInputStream(child.getInputStream());
        int length = in.readInt();
        if (length <= 0 || length > 16 * 1024 * 1024) throw new IllegalStateException("Invalid encoder response size");
        byte[] response = in.readNBytes(length);
        if (response.length != length) throw new EOFException();
        return response;
    }

    private synchronized Process worker() {
        if (closed) throw unavailable();
        if (worker == null || !worker.isAlive()) {
            var builder = new ProcessBuilder(python, "-I", script.toString(), "--model", model.toString(), "--serve")
                .redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().put("TOKENIZERS_PARALLELISM", "false");
            builder.environment().put("OPENBLAS_NUM_THREADS", "1");
            try {
                worker = builder.start();
            } catch (IOException failure) {
                throw unavailable();
            }
        }
        return worker;
    }

    private synchronized void discard(Process child) {
        if (child != null) child.toHandle().destroyForcibly();
        if (worker == child) worker = null;
    }

    private static void validate(Output result, int count) {
        if (result.vectors() == null || result.vectors().size() != count || count == 0) throw unavailable();
        if (result.vectors().getFirst() == null) throw unavailable();
        int dimension = result.vectors().getFirst().length;
        if (dimension == 0 || dimension > 1536) throw unavailable();
        for (float[] vector : result.vectors()) {
            if (vector == null || vector.length != dimension) throw unavailable();
            double norm = 0;
            for (double value : vector) norm += value * value;
            if (!Double.isFinite(norm) || norm <= 0) throw unavailable();
        }
    }

    private ResponseStatusException changed() {
        profileChanged = true;
        synchronized (this) { discard(worker); }
        return new ResponseStatusException(HttpStatus.CONFLICT, "The local model changed. Restart the backend and rebuild the semantic profile");
    }

    @Override
    @PreDestroy
    public synchronized void close() {
        closed = true;
        discard(worker);
        io.shutdown();
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The local embedding model is unavailable");
    }
}
