package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class RepositoryHistoryTest {
    @Test
    void evaluatesEachChangeBeforeLearningFromItsFiles() {
        var history = new ArrayList<RepositoryHistory.Revision>();
        for (int index = 0; index < 5; index++) {
            history.add(revision("anchor", "known"));
        }
        history.add(revision("anchor", "new"));
        var result = RepositoryHistory.evaluate(history);
        assertEquals(5, result.warmup());
        assertEquals(1, result.cases());
        assertTrue(result.metrics().stream().allMatch(metric -> metric.recall() == 0));

        history.add(revision("anchor", "new"));
        assertTrue(RepositoryHistory.evaluate(history).metrics().stream().allMatch(metric -> metric.recall() == 0.5));
    }

    @Test
    void comparesEqualWindowsAndReportsFilesThatStoppedChanging() {
        var result = RepositoryHistory.hotspots(List.of(
            revision("old"), revision("old"), revision("new"), revision("new", "other")));
        assertEquals(2, result.window());
        assertEquals(new RepositoryHistory.Hotspot("new", 0, 2), result.files().getFirst());
        assertTrue(result.files().contains(new RepositoryHistory.Hotspot("old", 2, 0)));
    }

    @Test
    void reportsChangedFilesWhenOnlyOneCommitIsAvailable() {
        var result = RepositoryHistory.hotspots(List.of(revision("src/session.ts")));
        assertEquals(0, result.window());
        assertEquals(1, result.recentWindow());
        assertEquals(List.of(new RepositoryHistory.Hotspot("src/session.ts", 0, 1)), result.files());
    }

    private static RepositoryHistory.Revision revision(String... files) {
        return new RepositoryHistory.Revision("", List.of(files));
    }
}
