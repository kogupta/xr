package xr.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.harness.Fake;
import xr.harness.HarnessName;
import xr.ide.Ide;
import xr.model.Effort;
import xr.session.Kind;
import xr.session.Launcher;
import xr.session.Observer;
import xr.session.Review;
import xr.session.Runner;
import xr.session.TurnSpec;
import xr.state.Event;
import xr.state.ReviewId;
import xr.state.SessionId;
import xr.state.StateLog;
import xr.state.TurnNo;
import xr.unit.FakeUnits;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// The decisions of `xr recover --resume` and the framing of orchestrator text, on a state directory in a temporary directory with an in-memory user manager.
class TurnsTest {
    @TempDir
    Path dir;

    /// A first turn launched with a conversation id xr chose (claude's `--session-id`), whose unit then disappears: lost.
    Review lostFirstTurn(boolean harnessStarted) throws Exception {
        var state = dir.resolve("state/xr");
        var log = StateLog.in(state);
        var units = new FakeUnits();
        var project = Files.createDirectories(dir.resolve("proj"));
        var launcher = new Launcher(log, units, Files.createDirectories(dir.resolve("config")));
        var receipt = launcher.launch(new Launcher.Request(Optional.empty(), HarnessName.FAKE, Optional.empty(), false, h -> {
            var runDir = Runner.newRunDir(state);
            var kind = new Kind.Impl(new Fake(), Ide.OFF);
            var review = new Review(ReviewId.of(runDir.getFileName().toString()), kind, "/script.json", project, List.of(), "t", runDir, Optional.empty(),
                    new ArrayList<>());
            return new Launcher.Prepared(new TurnSpec.Agent(review, kind, TurnNo.FIRST, "brief", Effort.LOW, Duration.ofMinutes(5), Ide.Nav.NONE,
                    Optional.of(new SessionId("reserved-uuid"))), List.of(), List.of());
        })).orElseThrow();
        if (harnessStarted) log.append(new Event.Started(receipt.id(), receipt.turn(), Instant.now(), 1, "inv", dir.resolve("turn-1.jsonl")));
        units.gone(receipt.unit());
        Observer.sweepAll(log, units);
        var review = log.readQuietly().find(receipt.id());
        assertEquals("lost", review.latest().stateKey());
        return review;
    }

    @Test
    void aFirstTurnThatNeverStartedHasNoConversationToResume() throws Exception {
        var review = lostFirstTurn(false);
        assertEquals(Optional.empty(), Turns.harnessSession(review, review.latest()), "claude never created the reserved id");
    }

    @Test
    void aFirstTurnThatStartedResumesTheReservedConversation() throws Exception {
        var review = lostFirstTurn(true);
        assertEquals(Optional.of(new SessionId("reserved-uuid")), Turns.harnessSession(review, review.latest()));
    }

    @Test
    void followUpsAndNotificationsAreFramedAndEscaped() {
        var id = ReviewId.of("20261110-160642");
        assertEquals("<xr-message kind=\"follow-up\" session=\"20261110-160642\" turn=\"2\">\nuse a &lt;b&gt; &amp; &quot;c&quot;\n</xr-message>\n",
                Turns.framed(Turns.MessageKind.FOLLOW_UP, id, new TurnNo(2), "use a <b> & \"c\""));
        assertEquals("<xr-message kind=\"notification\" session=\"20261110-160642\" turn=\"3\">\nResume working from where you stopped.\n</xr-message>\n",
                Turns.framed(Turns.MessageKind.NOTIFICATION, id, new TurnNo(3), Turns.RESUME));
    }

    @Test
    void aMissingBriefOrMessageFileIsAUsageErrorNamingIt() {
        var missing = dir.resolve("nope.md");
        var brief = assertThrows(UserError.class, () -> Args.readArg(missing.toString(), true));
        assertEquals("no such file: " + missing, brief.getMessage());
        var message = assertThrows(UserError.class, () -> Args.readArg("@" + missing, false));
        assertEquals("no such file: " + missing, message.getMessage());
    }
}
