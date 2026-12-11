package xr.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/// `xr template`: the handoff brief and the advisor suffix.
class TemplatesTest {
    @TempDir
    Path home;

    @Test
    void handoffHasEverySection() throws Exception {
        var r = new XrProcess(home).run("template", "handoff", "--title", "Fix the cache");
        assertEquals(0, r.exit(), r.err());
        assertTrue(r.out().startsWith("# Fix the cache\n"));
        for (var h : List.of("Task", "Context", "Relevant files", "Current state", "What was tried", "Decisions", "Acceptance criteria", "Constraints")) {
            assertTrue(r.out().contains("\n## " + h + "\n"), h);
        }
        assertTrue(r.out().contains("Investigate-only means do not edit"));
    }

    @Test
    void advisorIsAnalysisOnly() throws Exception {
        var r = new XrProcess(home).run("template", "advisor");
        assertEquals(0, r.exit());
        assertTrue(r.out().contains("analysis only"));
    }

    @Test
    void unknownOrBareTemplateIsAUsageError() throws Exception {
        var xr = new XrProcess(home);
        for (var args : List.of(List.of("template"), List.of("template", "nope"), List.of("template", "subagent"))) {
            var r = xr.run(args.toArray(String[]::new));
            assertEquals(2, r.exit(), r.err());
            assertTrue(r.err().contains("usage:"), r.err());
        }
    }
}
