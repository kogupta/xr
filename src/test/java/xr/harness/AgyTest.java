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
    void unsupportedKindsAndAccessCannotBeConstructed() {
        var agy = new Agy();
        assertEquals("agy runs implementation sessions and chores", assertThrows(UserError.class, () -> new Kind.Review(agy, Ide.AUTO)).getMessage());
        assertEquals("agy runs implementation sessions and chores",
                assertThrows(UserError.class, () -> new Kind.Plan(agy, Ide.AUTO, new PlanSpec(run.resolve("PLAN.md")))).getMessage());
        assertThrows(UserError.class, () -> new Kind.Impl(agy, Ide.AUTO, Kind.Access.FULL));
        assertThrows(UserError.class, () -> new Kind.Impl(agy, Ide.AUTO).withIde(Ide.REQUIRE));
    }

    @Test
    void autoRunsWithoutIdeToolsEvenWhenFacadeIsConfigured() throws Exception {
        Files.writeString(run.resolve(".mcp.json"), "{\"mcpServers\":{\"idea-facade4j\":{\"url\":\"http://localhost:1/mcp\"}}}");
        assertEquals(Ide.Nav.NONE, IntelliJ.nav(new Kind.Impl(new Agy(), Ide.AUTO), run));
    }
}
