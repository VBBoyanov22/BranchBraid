package dev.branchbraid.platform;

import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertTrue;

class SnapshotWorkerBudgetTest {
    @TempDir Path scratch;

    @Test
    void fetchedPackDoesNotCountTowardGeneratedArtifactBudget() throws Exception {
        Path repo = Files.createDirectory(scratch.resolve("repo.git"));
        try (var pack = new RandomAccessFile(repo.resolve("pack").toFile(), "rw")) {
            pack.setLength(40L * 1024 * 1024);
        }
        Path script = scratch.resolve("fixture.py");
        Files.writeString(script, """
            import json, sys
            from pathlib import Path
            out = Path(sys.argv[sys.argv.index('--output') + 1])
            sha = sys.argv[sys.argv.index('--commit') + 1]
            out.write_text(json.dumps({'pipeline': '%s', 'counts': {}, 'commit': sha}))
            """.formatted(SnapshotWorker.PIPELINE));
        var worker = new SnapshotWorker(script.toString(), "python3", new ObjectMapper());
        String commit = "a".repeat(40);
        assertTrue(worker.buildArtifact(repo, commit, false, null).contains(commit));
    }
}
