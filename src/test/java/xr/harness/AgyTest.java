package xr.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.cli.UserError;
import xr.ide.Ide;
import xr.ide.IntelliJ;
import xr.model.Effort;
import xr.model.Model;
import xr.plan.PlanSpec;
import xr.session.Kind;
import xr.session.Review;
import xr.session.TurnSpec;
import xr.state.ReviewId;
import xr.state.SessionId;
import xr.state.TurnNo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class AgyTest {
    @TempDir
    Path run;

    Review review(Kind kind, String model, Optional<SessionId> session) {
        return new Review(ReviewId.of("r1"), kind, model, run, List.of(), "t", run, session, new ArrayList<>());
    }

    @Test
    void catalogGroupsEffortSuffixesAndSkipsOtherIds() {
        var catalog = AgyModels.catalog(List.of("gemini-4-neon-low", "gemini-4-neon-medium", "gemini-4-neon-high", "gemini-4-neon-xhigh",
                "gemini-4-hydrogen-high", "gemini-4-carbon-low", "gemini-4-carbon-medium", "gemini-4-carbon-high",
                "gemini-pro-orchestrator", "gemini", "gemini-4-neon-unknown", "gemini-4-neon-medium"));
        assertEquals(List.of(new Model("gemini-4-neon", List.of(Effort.LOW, Effort.MEDIUM, Effort.HIGH, Effort.XHIGH)),
                new Model("gemini-4-hydrogen", List.of(Effort.HIGH)),
                new Model("gemini-4-carbon", List.of(Effort.LOW, Effort.MEDIUM, Effort.HIGH))), catalog.models());
        assertEquals("gemini-4-neon", catalog.resolve("gemini-4-neon", Effort.MEDIUM).id());
        assertThrows(UserError.class, () -> catalog.resolve("gemini-4-carbon", Effort.XHIGH));
    }

    @Test
    void firstAndResumedImplTurns() throws Exception {
        Files.writeString(run.resolve("nudge.md"), "the nudge");
        var agy = new Agy();
        var kind = new Kind.Impl(agy, Ide.AUTO);
        var first = review(kind, "gemini-4-neon", Optional.empty());
        assertEquals(List.of("agy", "--model", "gemini-4-neon-medium", "--output-format", "stream-json", "--disable-slash-commands",
                "--print-timeout", "5400s", "-p", "the nudge\n---\n\ndo it"),
                agy.command(new TurnSpec.Agent(first, kind, TurnNo.FIRST, "do it", Effort.MEDIUM, Duration.ofMinutes(90), Ide.Nav.NONE)));
        var resumed = review(kind, "gemini-4-hydrogen", Optional.of(new SessionId("conv-1")));
        assertEquals(List.of("agy", "--model", "gemini-4-hydrogen-high", "--output-format", "stream-json", "--disable-slash-commands",
                "--print-timeout", "1200s", "--conversation", "conv-1", "-p", "continue"),
                agy.command(new TurnSpec.Agent(resumed, kind, new TurnNo(2), "continue", Effort.HIGH, Duration.ofMinutes(20), Ide.Nav.NONE)));
    }

    @Test
    void choreArgvIsUnchanged() throws Exception {
        Files.writeString(run.resolve("nudge.md"), "the chore nudge");
        var agy = new Agy();
        var first = review(new Kind.Chore(agy), "gemini-pro-orchestrator", Optional.empty());
        assertEquals(List.of("agy", "--model", "gemini-pro-orchestrator", "--output-format", "stream-json", "--disable-slash-commands",
                "--print-timeout", "1800s", "-p", "the chore nudge\n---\n\ndo it"),
                agy.command(new TurnSpec.Chore(first, TurnNo.FIRST, "do it", Duration.ofMinutes(30))));
        assertEquals(List.of("agy", "--model", "gemini-pro-orchestrator", "--output-format", "stream-json", "--disable-slash-commands",
                "--print-timeout", "1800s", "--conversation", "conv-1", "-p", "continue"),
                agy.command(new TurnSpec.Chore(first.withSession(new SessionId("conv-1")), new TurnNo(2), "continue", Duration.ofMinutes(30))));
    }

    @Test
    void reviewAndPlanPassModePlanAndAddDirsOnInitialAndResumedTurns() throws Exception {
        Files.writeString(run.resolve("nudge.md"), "the nudge");
        var agy = new Agy();
        var externalPlanDir = run.resolve("ext-plan");
        var extraRepo = run.resolve("extra-repo");
        var planKind = new Kind.Plan(agy, Ide.AUTO, new PlanSpec(externalPlanDir.resolve("PLAN.md")));
        var r1 = new Review(ReviewId.of("r-plan"), planKind, "gemini-4-hydrogen", run, List.of(externalPlanDir, extraRepo), "t", run, Optional.empty(), new ArrayList<>());
        var cmd1 = agy.command(new TurnSpec.Agent(r1, planKind, TurnNo.FIRST, "review plan", Effort.HIGH, Duration.ofMinutes(30), Ide.Nav.NONE));
        assertTrue(cmd1.contains("--mode"));
        assertEquals("plan", cmd1.get(cmd1.indexOf("--mode") + 1));
        assertEquals(List.of(externalPlanDir.toString(), extraRepo.toString()),
                java.util.stream.IntStream.range(0, cmd1.size() - 1)
                        .filter(i -> cmd1.get(i).equals("--add-dir"))
                        .mapToObj(i -> cmd1.get(i + 1)).toList());

        var r2 = r1.withSession(new SessionId("conv-plan-1"));
        var cmd2 = agy.command(new TurnSpec.Agent(r2, planKind, new TurnNo(2), "round 2", Effort.HIGH, Duration.ofMinutes(30), Ide.Nav.NONE));
        assertTrue(cmd2.contains("--mode"));
        assertTrue(cmd2.contains("--conversation"));
        assertEquals(List.of(externalPlanDir.toString(), extraRepo.toString()),
                java.util.stream.IntStream.range(0, cmd2.size() - 1)
                        .filter(i -> cmd2.get(i).equals("--add-dir"))
                        .mapToObj(i -> cmd2.get(i + 1)).toList());
    }

    @Test
    void unsupportedAccessAndStrictAreRefused() {
        var agy = new Agy();
        assertDoesNotThrow(() -> new Kind.Review(agy, Ide.AUTO));
        assertDoesNotThrow(() -> new Kind.Plan(agy, Ide.REQUIRE, new PlanSpec(run.resolve("PLAN.md"))));
        assertThrows(UserError.class, () -> new Kind.Impl(agy, Ide.AUTO, Kind.Access.FULL));
        assertThrows(UserError.class, () -> new Kind.Impl(agy, Ide.AUTO).withIde(Ide.STRICT));
    }

    @Test
    void ambientMcpSafetyChecksProtectReadOnlyReviewsAndIdeOff() {
        var agy = new Agy();
        var mutatingList = """
                NAME            TYPE   STATUS   COMMAND/URL
                idea            http   enabled  http://127.0.0.1:64342/stream
                idea-facade4j   http   enabled  http://127.0.0.1:29171/mcp
                """;
        var readOnlyList = """
                NAME            TYPE   STATUS   COMMAND/URL
                idea-facade4j   http   enabled  http://127.0.0.1:29171/mcp-ro
                """;
        var emptyList = """
                NAME            TYPE   STATUS   COMMAND/URL
                atlassian       http   enabled  https://mcp.atlassian.com/v2/mcp
                """;

        // Mutating ambient servers are refused on review/plan for auto, require, AND off
        assertTrue(Agy.validateAmbientMcp(mutatingList, new Kind.Review(agy, Ide.AUTO)).isPresent());
        assertTrue(Agy.validateAmbientMcp(mutatingList, new Kind.Review(agy, Ide.REQUIRE)).isPresent());
        assertTrue(Agy.validateAmbientMcp(mutatingList, new Kind.Review(agy, Ide.OFF)).isPresent());

        // Read-only /mcp-ro is allowed on review/plan for auto and require, but refused on --ide off
        assertTrue(Agy.validateAmbientMcp(readOnlyList, new Kind.Review(agy, Ide.AUTO)).isEmpty());
        assertTrue(Agy.validateAmbientMcp(readOnlyList, new Kind.Review(agy, Ide.REQUIRE)).isEmpty());
        assertTrue(Agy.validateAmbientMcp(readOnlyList, new Kind.Review(agy, Ide.OFF)).isPresent());

        // Aliased mutating IDE server (e.g. ide-write -> /mcp) is also caught on review and --ide off
        var aliasedList = """
                NAME            TYPE   STATUS   COMMAND/URL
                ide-write       http   enabled  http://127.0.0.1:29171/mcp
                """;
        assertTrue(Agy.validateAmbientMcp(aliasedList, new Kind.Review(agy, Ide.AUTO)).isPresent());
        assertTrue(Agy.validateAmbientMcp(aliasedList, new Kind.Review(agy, Ide.OFF)).isPresent());

        // Empty IDE MCP allows auto and off, refuses require
        assertTrue(Agy.validateAmbientMcp(emptyList, new Kind.Review(agy, Ide.AUTO)).isEmpty());
        assertTrue(Agy.validateAmbientMcp(emptyList, new Kind.Review(agy, Ide.OFF)).isEmpty());
        assertTrue(Agy.validateAmbientMcp(emptyList, new Kind.Review(agy, Ide.REQUIRE)).isPresent());
    }
}
