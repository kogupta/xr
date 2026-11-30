package xr.plan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PlanCheckTest {
    static final String PLAN = """
            # A plan

            ## Goal
            Deliver a checker.

            ## Checks
            - C1: Works.
            - C2: Documented.

            ## Budget
            1h

            ## Tasks
            | Task | Cost | After | Unblocks | Work |
            | --- | --- | --- | --- | --- |
            | T1 | 10m | - | C1 | Parse |
            | T2 | 20m | T1 | C1 | Schedule |
            | T3 | 5m | T1 | C2 | Document |
            | T4 | 10m | T2, T3 | C1 | Integrate |
            | T5 | 2m | - | C2 | Independent |

            ## Not doing
            - Resource limits.
            """;

    static PlanCheck.Result.Valid valid(String text) {
        var result = PlanCheck.check(text);
        assertInstanceOf(PlanCheck.Result.Valid.class, result, result.toString());
        return (PlanCheck.Result.Valid) result;
    }

    static String errors(String text) {
        var result = PlanCheck.check(text);
        assertInstanceOf(PlanCheck.Result.Invalid.class, result);
        return String.join("\n", ((PlanCheck.Result.Invalid) result).errors());
    }

    @ParameterizedTest
    @CsvSource({"30m,30", "1.5h,90", "1d,480", "0.5d,240", "0.1h,6", "01m,1"})
    void costs(String input, long expected) {
        assertEquals(expected, PlanCheck.cost(input));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0m", "-1h", "1", "2w", "1.5m", "0.001h", "NaNh", "1e2m", "9223372036854775808m"})
    void invalidCosts(String input) {
        assertThrows(IllegalArgumentException.class, () -> PlanCheck.cost(input));
    }

    @Test
    void cpmHandlesBranchesJoinsAndDisconnectedTasks() {
        var schedule = valid(PLAN).schedule();
        assertEquals(new PlanCheck.Timing(0, 10, 0), schedule.times().get("T1"));
        assertEquals(new PlanCheck.Timing(10, 30, 0), schedule.times().get("T2"));
        assertEquals(new PlanCheck.Timing(10, 15, 15), schedule.times().get("T3"));
        assertEquals(new PlanCheck.Timing(30, 40, 0), schedule.times().get("T4"));
        assertEquals(new PlanCheck.Timing(0, 2, 38), schedule.times().get("T5"));
        assertEquals(List.of("T1", "T2", "T4"), schedule.criticalPath());
        assertEquals(40, schedule.makespan());
        assertEquals(47, schedule.total());
        assertEquals(List.of(List.of("T1", "T5"), List.of("T2", "T3"), List.of("T4")), schedule.waves());
        var report = PlanCheck.report(valid(PLAN));
        assertTrue(report.contains("T1 --> T2"));
        assertTrue(report.contains("T3 --> T4"));
        assertTrue(report.contains("class T1,T2,T4 critical"));
        assertTrue(report.contains("47m / 60m budget"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Goal", "Checks", "Budget", "Tasks", "Not doing"})
    void missingAndEmptySections(String name) {
        var start = PLAN.indexOf("## " + name);
        var end = PLAN.indexOf("\n## ", start + 1);
        if (end < 0) end = PLAN.length();
        assertTrue(errors(PLAN.substring(0, start) + PLAN.substring(end)).contains(name + " [section]"));
        assertTrue(errors(PLAN.substring(0, start) + "## " + name + "\n" + PLAN.substring(end)).contains(name + " [section]"));
    }

    @Test
    void reportsAllStructuralErrorsTogether() {
        var bad = PLAN.replace("- C1: Works.", "- C1: Works.\n- C1: Duplicate.\n- C7: Uncovered.\n- invalid check\n- C8:")
                .replace("1h", "1m")
                .replace("| T1 | 10m | - | C1 | Parse |", "| T1 | bad | T9 | C9 | |\n| T1 | 1m | - | C1 | Duplicate |")
                .replace("| T2 | 20m | T1 | C1 | Schedule |", "| T2 | 20m | T4 | | Schedule |")
                .replace("| T5 | 2m | - | C2 | Independent |", "| T5 | broken |\n| X1 | 1m | wrong | C1 | Work |")
                .replace("- Resource limits.", "No list.");
        var errors = errors(bad);
        for (var expected : List.of("Checks C1: duplicate", "Checks C7: no task", "malformed check", "Tasks T1: malformed cost", "Tasks T1: duplicate",
                "Tasks T1: After names unknown task T9", "Tasks T1: Unblocks names unknown check C9", "Tasks T1: Work is empty",
                "Tasks T2: Unblocks", "Tasks T5: malformed task row", "Tasks X1: malformed task ID", "Tasks X1: malformed After",
                "Not doing [section]", "total task cost", "exceeds budget 1m", "cycle")) assertTrue(errors.contains(expected), expected + "\n" + errors);
        assertTrue(errors.contains("T2 -> T4 -> T2"), errors);
        assertTrue(errors(PLAN.replace("1h", "bad")).contains("Budget [section]: malformed cost"));
        assertTrue(errors(PLAN.replace("| Task |", "| Missing |")).contains("Tasks [header]"));
        assertTrue(errors(PLAN.replace("| --- | --- | --- | --- | --- |", "| bad |")).contains("Tasks [separator]"));
        assertTrue(errors(PLAN.replaceAll("(?m)^\\| T[0-9].*\\n", "")).contains("Tasks [section]: at least one task"));
        assertTrue(errors(PLAN.replace("| T1 | 10m | -", "| T1 | 10m | T1")).contains("T1 -> T1: cycle"));
    }

    @Test
    void columnsCanBeReorderedAndExtendedAndHeadingCaseIgnored() {
        var reordered = PLAN.replace("| Task | Cost | After | Unblocks | Work |", "| Work | Cost | After | Unblocks | Task | Extra |")
                .replace("| --- | --- | --- | --- | --- |", "| --- | --- | --- | --- | --- | --- |")
                .replaceAll("(?m)^\\| (T[0-9]+) \\| (.*?) \\| (.*?) \\| (.*?) \\| (.*?) \\|$", "| $5 | $2 | $3 | $4 | $1 | ignored |")
                .replace("## Goal", "## GOAL");
        assertEquals(valid(PLAN).schedule(), valid(reordered).schedule());
    }

    @Test
    void writesReplaceOrAppendWithoutChangingOtherBytes() {
        for (var newline : List.of("\n", "\r\n")) {
            var prefix = PLAN.replace("\n", newline);
            var suffix = "## Other" + newline + "Keep  spaces  and ü." + newline;
            var original = prefix + "## sChEdUlE" + newline + "old" + newline + "```mermaid" + newline + "## not a heading" + newline + "```" + newline + suffix;
            var replaced = PlanCheck.writeSchedule(original, valid(original));
            assertTrue(replaced.startsWith(prefix));
            assertTrue(replaced.endsWith(suffix));
            assertFalse(replaced.contains("old"));
            assertTrue(replaced.contains("graph LR"));
            assertEquals(replaced, PlanCheck.writeSchedule(replaced, valid(replaced)));
            var noSchedule = prefix + suffix.stripTrailing();
            var appended = PlanCheck.writeSchedule(noSchedule, valid(noSchedule));
            assertTrue(appended.startsWith(noSchedule + newline));
            assertTrue(appended.contains("## Schedule" + newline));
            valid(appended);
        }
    }

    @Test
    void workPlanIsAValidFixture() throws Exception {
        var result = valid(Files.readString(Path.of("docs/plans/plan-check.md")));
        assertEquals(540, result.schedule().total());
        assertEquals(480, result.schedule().makespan());
        assertEquals(List.of("T1", "T2", "T3", "T4", "T6"), result.schedule().criticalPath());
    }

    @Test
    void scheduleReplacementIncludesSubheadings() {
        var original = PLAN + "## Schedule\nold\n### Details\nstale\n## Appendix\nkeep\n";
        var replaced = PlanCheck.writeSchedule(original, valid(original));
        assertFalse(replaced.contains("stale"));
        assertTrue(replaced.endsWith("## Appendix\nkeep\n"));
        valid(PLAN.replace("Deliver a checker.", "Deliver a checker.\n### Context\nMore detail."));
    }

    @Test
    void goalKeepsSubheadingsAndFencedHeadingsAsText() {
        var goal = "Deliver a checker.\n### Sub\nKeep this goal detail.\n```markdown\n## Goal\nFenced, not a section.\n```\n~~~markdown\n## Budget\nNot a budget.\n~~~";
        assertEquals(goal, valid(PLAN.replace("Deliver a checker.", goal)).plan().goal());
    }

    @Test
    void scheduleSubheadingCannotSupplyOrShadowTheGoal() {
        var schedule = "## Schedule\n### Goal\nStale goal.\n";
        assertEquals("Deliver a checker.", valid(schedule + PLAN).plan().goal());
        assertTrue(errors(schedule + PLAN.replace("## Goal", "### Goal")).contains("Goal [section]: missing or empty section"));
    }

    @Test
    void levelThreeHeadingsCannotDefineRequiredSections() {
        var errors = errors(PLAN.replace("## ", "### "));
        for (var name : List.of("Goal", "Checks", "Budget", "Tasks", "Not doing")) {
            assertTrue(errors.contains(name + " [section]: missing or empty section"), errors);
        }
    }

    @Test
    void escapedPipesAreCellTextIncludingInIgnoredColumns() {
        var extended = PLAN.lines().map(line -> {
            if (line.startsWith("| Task")) return line + " Notes |";
            if (line.startsWith("| ---")) return line + " --- |";
            if (line.startsWith("| T")) return line + " ignored\\|note |";
            return line;
        }).collect(java.util.stream.Collectors.joining("\n")).replace("Parse", "Handle A\\|B");
        var parsed = valid(extended);
        assertEquals("Handle A|B", parsed.plan().tasks().getFirst().work());
        assertEquals(valid(PLAN).schedule(), parsed.schedule());
        var trailing = PLAN.replace("| Parse |", "| Handle A\\|");
        assertEquals("Handle A|", valid(trailing).plan().tasks().getFirst().work());
    }

    @ParameterizedTest
    @ValueSource(strings = {"~~~", "~~~~", "```", "````"})
    void writingKeepsFencedScheduleExamplesInGoal(String fence) {
        var inner = fence.length() == 4 ? fence.substring(1) : fence.charAt(0) == '`' ? "~~~" : "```";
        var goal = "Deliver a checker.\n" + fence + "markdown\n" + inner + "\n## Schedule\nkeep\n" + fence;
        for (var newline : List.of("\n", "\r\n")) {
            var original = PLAN.replace("Deliver a checker.", goal).replace("\n", newline);
            var appended = PlanCheck.writeSchedule(original, valid(original));
            assertTrue(appended.startsWith(original + newline + "## Schedule" + newline));
            assertEquals(goal, valid(appended).plan().goal());
            assertEquals(appended, PlanCheck.writeSchedule(appended, valid(appended)));
        }
    }
}
