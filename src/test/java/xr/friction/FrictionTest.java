package xr.friction;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.state.ReviewId;
import xr.state.StateLog;
import xr.state.TurnNo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// Fingerprints, the line format of `friction.jsonl`, and recording under the state lock.
class FrictionTest {
    static Friction.Occurred occurred(FrictionKind kind, String detail, Optional<ReviewId> session, Optional<TurnNo> turn) {
        return Friction.Occurred.of(Instant.parse("2026-11-10T10:00:00Z"), kind, Friction.Source.XR, Optional.of("codex"), Optional.of("gpt-6.1-sol"), session, turn,
                Optional.empty(), detail);
    }

    @Test
    void occurrencesThatDifferInIdsPathsAndNumbersShareAFingerprint() {
        var a = Friction.fingerprint(FrictionKind.USAGE_ERROR, "ask: no review 20261105-032116; see `xr list`");
        var b = Friction.fingerprint(FrictionKind.USAGE_ERROR, "ask: no review 20261110-101010-2; see `xr list`");
        assertEquals(a, b);
        assertTrue(a.matches("usage-error-[0-9a-f]{8}"), a);
        assertEquals(Friction.fingerprint(FrictionKind.USAGE_ERROR, "start: no such file: /home/a/brief.md"),
                Friction.fingerprint(FrictionKind.USAGE_ERROR, "start: no such file: /tmp/x/other.md"));
        assertEquals(Friction.fingerprint(FrictionKind.TIMEOUT, "an impl turn was killed at --max-time 45m"),
                Friction.fingerprint(FrictionKind.TIMEOUT, "an impl turn was killed at --max-time 90m"));
        assertNotEquals(Friction.fingerprint(FrictionKind.USAGE_ERROR, "ask: unknown flag --foo"), Friction.fingerprint(FrictionKind.USAGE_ERROR, "wait: unknown flag --foo"));
        assertNotEquals(Friction.fingerprint(FrictionKind.USAGE_ERROR, "x"), Friction.fingerprint(FrictionKind.REPLY_REFUSED, "x"));
        // a word made of hex letters stays a word; a digest does not
        assertEquals("a <hex> was defaced", Friction.normalize("A 3fa9c1d2e4 was defaced"));
        assertEquals("<uuid> <path> <id> <q> <n>s", Friction.normalize("  11111111-2222-3333-4444-555555555555   ~/x/y  20261105-032116 'quoted value' 12s "));
        // a quoted identifier names the problem: distinct schema fields stay distinct, distinct values do not
        assertNotEquals(Friction.fingerprint(FrictionKind.MALFORMED_ENVELOPE, "a review envelope is malformed: missing or non-string field 'id'"),
                Friction.fingerprint(FrictionKind.MALFORMED_ENVELOPE, "a review envelope is malformed: missing or non-string field 'claim'"));
        assertEquals(Friction.fingerprint(FrictionKind.USAGE_ERROR, "chore: unknown agy model 'gemini-3.8-x'"),
                Friction.fingerprint(FrictionKind.USAGE_ERROR, "chore: unknown agy model 'gemini-4.0-y'"));
        assertEquals("unknown flag '--foo'", Friction.normalize("unknown flag '--foo'"));
    }

    @Test
    void detailsKeepTheirFirstLine() {
        var o = occurred(FrictionKind.BREAKER_TRIP, "ask: the retry breaker is tripped:\n  turn 3 lost", Optional.empty(), Optional.empty());
        assertEquals("ask: the retry breaker is tripped:", o.detail());
        assertEquals(Friction.DETAIL_MAX, occurred(FrictionKind.USAGE_ERROR, "x".repeat(1000), Optional.empty(), Optional.empty()).detail().length());
    }

    @Test
    void linesRoundTrip() {
        var o = occurred(FrictionKind.STALLED, "a review turn's log did not grow for 10m", Optional.of(ReviewId.of("20261110-101010")), Optional.of(new TurnNo(2)));
        assertEquals(o, Friction.parse(Friction.render(o)));
        var r = new Friction.Resolved(Instant.parse("2026-11-10T11:00:00Z"), o.fingerprint(), "0192ccb", Optional.of("the stall window"));
        assertEquals(r, Friction.parse(Friction.render(r)));
        assertThrows(IllegalArgumentException.class, () -> new Friction.Resolved(Instant.now(), o.fingerprint(), "HEAD", Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> Friction.parse("{\"ev\":\"friction\",\"ts\":\"2026-11-10T10:00:00Z\",\"kind\":\"nope\"}"));
    }

    @Test
    void turnScopedKindsAreRecordedOncePerTurn(@TempDir Path dir) throws Exception {
        var log = FrictionLog.of(StateLog.in(dir));
        var id = Optional.of(ReviewId.of("20261110-101010"));
        assertTrue(log.record(occurred(FrictionKind.STALLED, "a", id, Optional.of(TurnNo.FIRST)), r -> false));
        assertFalse(log.record(occurred(FrictionKind.STALLED, "b", id, Optional.of(TurnNo.FIRST)), r -> false));
        assertTrue(log.record(occurred(FrictionKind.STALLED, "a", id, Optional.of(new TurnNo(2))), r -> false));
        assertTrue(log.record(occurred(FrictionKind.USAGE_ERROR, "u", id, Optional.empty()), r -> false));
        assertTrue(log.record(occurred(FrictionKind.USAGE_ERROR, "u", id, Optional.empty()), r -> false));
        assertFalse(log.record(occurred(FrictionKind.USAGE_ERROR, "u", id, Optional.empty()), r -> true), "covered");
        assertEquals(4, log.read().occurrences().size());
        assertTrue(Files.exists(dir.resolve("friction.jsonl")));
        assertFalse(Files.exists(dir.resolve("reviews.jsonl")), "the event log is untouched");
    }

    @Test
    void aFailureToRecordIsSwallowed(@TempDir Path dir) throws Exception {
        var blocked = Files.writeString(dir.resolve("file"), "not a directory");
        var log = FrictionLog.of(StateLog.in(blocked.resolve("state")));
        assertFalse(log.record(occurred(FrictionKind.USAGE_ERROR, "u", Optional.empty(), Optional.empty()), r -> false));
    }

    @Test
    void unreadableLinesAreCountedAndSkipped(@TempDir Path dir) throws Exception {
        var log = FrictionLog.of(StateLog.in(dir));
        log.record(occurred(FrictionKind.USAGE_ERROR, "u", Optional.empty(), Optional.empty()));
        Files.writeString(log.file(), "not json\n{\"ev\":\"friction\"", java.nio.file.StandardOpenOption.APPEND);
        var read = log.read();
        assertEquals(1, read.occurrences().size());
        assertEquals(1, read.skipped(), "the unterminated last line is a write in progress");
        log.record(occurred(FrictionKind.USAGE_ERROR, "v", Optional.empty(), Optional.empty()));
        assertEquals(2, log.read().occurrences().size(), "a torn line is terminated before the next append");
    }
}
