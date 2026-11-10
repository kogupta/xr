package xr.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.session.Kind;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/// `xr template`: the handoff brief, the advisor suffix and the subagent brief with its envelope contract and marker.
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
    void subagentEndsWithTheContractAndTheMarker() throws Exception {
        var xr = new XrProcess(home);
        var review = xr.run("template", "subagent", "--kind", "review");
        assertEquals(0, review.exit(), review.err());
        assertTrue(review.out().strip().endsWith("<xr-envelope-contract kind=\"review\"/>"), review.out());
        assertTrue(review.out().contains("\"status\": \"done\"") && review.out().contains("\"verdict\""));
        assertFalse(review.out().contains("{{"), review.out());
        var impl = xr.run("template", "subagent", "--kind", "impl");
        assertTrue(impl.out().strip().endsWith("<xr-envelope-contract kind=\"impl\"/>"));
        assertTrue(impl.out().contains("files_modified"));
        assertEquals(2, xr.run("template", "subagent").exit());
        assertEquals(2, xr.run("template", "subagent", "--kind", "chore").exit());
        assertEquals(2, xr.run("template", "handoff", "--kind", "review").exit());
        assertEquals(2, xr.run("template", "nope").exit());
        assertEquals(Templates.marker(Kind.Name.PLAN), "<xr-envelope-contract kind=\"plan\"/>");
    }
}
