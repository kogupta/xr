package xr.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.state.Event;
import xr.state.TurnNo;
import xr.state.TurnStatus;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// What `xr list --json` says a session needs.
class AttentionTest {
    static final Duration STALL = Duration.ofMinutes(10);

    Optional<Attention.Need> need(TestState s, xr.state.ReviewId id) throws Exception {
        var h = s.history();
        var r = h.find(id);
        return Attention.of(h, r, r.latest(), STALL, Instant.now());
    }

    @Test
    void endedTurns(@TempDir Path dir) throws Exception {
        var s = new TestState(dir);
        for (var c : List.of(new Object[] {TurnStatus.DONE, null}, new Object[] {TurnStatus.BLOCKED, Attention.Need.BLOCKED},
                new Object[] {TurnStatus.FAILED, Attention.Need.FAILED}, new Object[] {TurnStatus.MALFORMED, Attention.Need.FAILED},
                new Object[] {TurnStatus.TIMEOUT, Attention.Need.FAILED}, new Object[] {TurnStatus.HARNESS_FAILED, Attention.Need.FAILED},
                new Object[] {TurnStatus.QUESTION, Attention.Need.QUESTION})) {
            var r = s.start();
            s.end(r.id(), TurnNo.FIRST, (TurnStatus) c[0]);
            assertEquals(Optional.ofNullable((Attention.Need) c[1]), need(s, r.id()), c[0].toString());
        }
    }

    @Test
    void anAnsweredQuestionNeedsNothing(@TempDir Path dir) throws Exception {
        var s = new TestState(dir);
        var r = s.start();
        s.end(r.id(), TurnNo.FIRST, TurnStatus.QUESTION);
        s.log.append(new Event.Answer(r.id(), TurnNo.FIRST, Instant.now(), List.of(new Event.AnswerItem(new xr.envelope.Envelope.QuestionId("Q1"), "a")), Optional.empty()));
        assertEquals(Optional.empty(), need(s, r.id()));
    }

    @Test
    void lostAndStalledTurns(@TempDir Path dir) throws Exception {
        var s = new TestState(dir);
        java.nio.file.Files.writeString(s.config.resolve(Slots.FILE), "fake=3\n");
        var lost = s.start();
        s.log.append(new Event.Lost(lost.id(), TurnNo.FIRST, Instant.now(), Optional.empty(), Optional.empty()));
        assertEquals(Optional.of(Attention.Need.LOST), need(s, lost.id()));
        var quiet = s.start();
        var h = s.history();
        var log = h.find(quiet.id()).latest().log();
        s.log.append(new Event.Started(quiet.id(), TurnNo.FIRST, Instant.now().minus(Duration.ofMinutes(20)), 1, "inv", log));
        assertEquals(Optional.of(Attention.Need.STALLED), need(s, quiet.id()));
        var busy = s.start();
        s.log.append(new Event.Started(busy.id(), TurnNo.FIRST, Instant.now(), 1, "inv", s.history().find(busy.id()).latest().log()));
        assertEquals(Optional.empty(), need(s, busy.id()));
        var json = Attention.json(s.history(), s.history().find(quiet.id()), STALL, Instant.now());
        assertEquals("stalled", json.get("state"));
        assertEquals("xr status " + quiet.id() + ", or xr cancel " + quiet.id(), json.get("next"));
    }
}
