package xr.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PlanCheckCliTest {
    @TempDir
    Path home;

    String fixture() throws Exception {
        return Files.readString(Path.of("docs/plans/plan-check.md"));
    }

    @Test
    void commandChecksTheWorkPlanAndWritesOnlyValidPlans() throws Exception {
        var xr = new XrProcess(home);
        var plan = Files.writeString(home.resolve("plan.md"), fixture());
        var result = xr.run("plan-check", plan.toString());
        assertEquals(0, result.exit(), result.err());
        assertTrue(result.out().contains("Critical path: T1 -> T2 -> T3 -> T4 -> T6"), result.out());
        assertTrue(result.out().contains("Makespan: 480m"), result.out());
        assertEquals(fixture(), Files.readString(plan));
        var written = xr.run("plan-check", plan.toString(), "--write");
        assertEquals(0, written.exit(), written.err());
        var generated = Files.readString(plan);
        assertTrue(generated.startsWith(fixture()));
        assertTrue(generated.contains("## Schedule\n\n" + written.out()));
        assertEquals(0, xr.run("plan-check", plan.toString(), "--write").exit());
        assertEquals(generated, Files.readString(plan));
        var invalid = fixture().replace("| C1 | Parse", "| | Parse");
        Files.writeString(plan, invalid);
        var refused = xr.run("plan-check", plan.toString(), "--write");
        assertEquals(2, refused.exit(), refused.err());
        assertTrue(refused.out().contains("Tasks T1: Unblocks"), refused.out());
        assertEquals(invalid, Files.readString(plan));
        assertEquals(2, xr.run("plan-check").exit());
    }

    @Test
    void launchRefusesAnUnattachedTaskBeforeAnyModelTurn() throws Exception {
        var xr = new XrProcess(home);
        var plan = Files.writeString(home.resolve("plan.md"), fixture().replace("| C1 | Parse", "| | Parse"));
        var brief = Files.writeString(home.resolve("brief.md"), "Review the plan.");
        var result = xr.run("plan", "--model", "claude:opus", "--thinking", "high", "--project", home.toString(),
                "--plan", plan.toString(), "--ide", "off", brief.toString());
        assertEquals(2, result.exit(), result.err());
        assertTrue(result.err().contains("Tasks T1: Unblocks"), result.err());
        var log = xr.state().resolve("reviews.jsonl");
        assertTrue(!Files.exists(log) || Files.readString(log).isBlank(), "no session or model turn recorded");
    }

    @Test
    void askRechecksTheCurrentFileButRecordAndTemplateDoNotEnforceIt() throws Exception {
        var xr = new XrProcess(home);
        var plan = Files.writeString(home.resolve("plan.md"), fixture());
        var recorded = xr.run(Map.of(), RecordTest.REVIEW, "record", "--harness", "cc-subagent", "--model", "claude-opus-5-5",
                "--thinking", "high", "--kind", "plan", "--plan", plan.toString(), "--project", home.toString(), "-");
        assertEquals(3, recorded.exit(), recorded.out() + recorded.err());
        var before = Files.readString(xr.state().resolve("reviews.jsonl"));
        Files.writeString(plan, fixture().replace("| C1 | Parse", "| | Parse"));
        var refused = xr.run("ask", "Review the revised plan.");
        assertEquals(2, refused.exit(), refused.err());
        assertTrue(refused.err().contains("Tasks T1: Unblocks"), refused.err());
        assertEquals(before, Files.readString(xr.state().resolve("reviews.jsonl")));
        assertEquals(0, xr.run("template", "subagent", "--kind", "plan", "--plan", plan.toString()).exit());
        assertEquals(3, xr.run(Map.of(), RecordTest.REVIEW, "record", "--harness", "cc-subagent", "--model", "claude-opus-5-5",
                "--thinking", "high", "--kind", "plan", "--plan", plan.toString(), "--project", home.toString(), "-").exit());
    }
}
