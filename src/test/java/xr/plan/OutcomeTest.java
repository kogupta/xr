package xr.plan;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.cli.UserError;
import xr.state.ReviewId;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/// A throwaway git repository with a commit before the verdict and one after it that changes lines 20 to 21 of `src/A.java`.
class OutcomeTest {
    @TempDir
    Path repo;

    static final Instant VERDICT = Instant.parse("2026-01-02T00:00:00Z");

    void git(String date, String... args) throws IOException, InterruptedException {
        var cmd = new ArrayList<>(List.of("git", "-C", repo.toString(), "-c", "user.name=t", "-c", "user.email=t@example.invalid", "-c", "commit.gpgsign=false"));
        cmd.addAll(List.of(args));
        var pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("GIT_AUTHOR_DATE", date);
        pb.environment().put("GIT_COMMITTER_DATE", date);
        var p = pb.start();
        var out = new String(p.getInputStream().readAllBytes());
        assertEquals(0, p.waitFor(), out);
    }

    static String lines(int n, int changedFrom, int changedTo) {
        return IntStream.rangeClosed(1, n).mapToObj(i -> i >= changedFrom && i <= changedTo ? "changed " + i : "line " + i)
                .collect(Collectors.joining("\n", "", "\n"));
    }

    @BeforeEach
    void history() throws Exception {
        git("2026-01-01T00:00:00Z", "init", "-q");
        Files.createDirectories(repo.resolve("src"));
        Files.writeString(repo.resolve("src/A.java"), lines(40, 0, -1));
        Files.writeString(repo.resolve("src/B.java"), lines(10, 0, -1));
        git("2026-01-01T00:00:00Z", "add", ".");
        git("2026-01-01T00:00:00Z", "commit", "-q", "-m", "before");
        Files.writeString(repo.resolve("src/A.java"), lines(40, 20, 21));
        git("2026-01-03T00:00:00Z", "commit", "-q", "-am", "after");
        Files.writeString(repo.resolve("src/B.java"), lines(10, 1, 10)); // uncommitted: never counts
    }

    Outcome.Candidate candidate(String id, String evidence) {
        return new Outcome.Candidate(new Calibration.FindingKey(ReviewId.of("r1"), new FindingId(id)), repo, VERDICT, evidence);
    }

    @Test
    void aLaterCommitNearTheCitedLinesCounts() throws Exception {
        var changed = Outcome.changed(List.of(
                candidate("F1", "src/A.java:20 the bug"),          // the changed line itself
                candidate("F2", "src/A.java:15-17 the caller"),    // ends 3 lines before the change
                candidate("F3", "src/A.java:5 far away"),          // untouched
                candidate("F4", "src/B.java:2 only uncommitted"),  // only a working-tree change
                candidate("F5", "no citation"),
                candidate("F6", "src/Missing.java:3")), repo);
        assertEquals(Set.of("F1", "F2"), changed.stream().map(k -> k.finding().value()).collect(Collectors.toSet()));
    }

    @Test
    void nothingBeforeTheFirstCommitAndNothingOutsideTheRepo(@TempDir Path elsewhere) throws Exception {
        var early = new Outcome.Candidate(new Calibration.FindingKey(ReviewId.of("r1"), new FindingId("F1")), repo, Instant.parse("2025-01-01T00:00:00Z"),
                "src/A.java:20");
        var outside = new Outcome.Candidate(new Calibration.FindingKey(ReviewId.of("r2"), new FindingId("F1")), elsewhere, VERDICT, "src/A.java:20");
        assertEquals(Set.of(), Outcome.changed(List.of(early, outside), repo));
        assertThrows(UserError.class, () -> Outcome.changed(List.of(), elsewhere));
    }

    @Test
    void hunkRanges() {
        var diff = "@@ -20,2 +20,2 @@\n-a\n-b\n+c\n+d\n@@ -30 +30 @@\n-x\n+y\n@@ -35,0 +36,1 @@\n+z\n";
        var ranges = Outcome.oldRanges(diff).stream().map(r -> r[0] + "-" + r[1]).toList();
        assertEquals(List.of("20-21", "30-30", "35-36"), ranges);
        assertTrue(Outcome.touches(Outcome.oldRanges(diff), 24, 24));
        assertFalse(Outcome.touches(Outcome.oldRanges(diff), 25, 26));
    }
}
