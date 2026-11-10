package xr.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.friction.Friction;
import xr.friction.FrictionKind;
import xr.friction.FrictionLog;
import xr.friction.Health;
import xr.json.Json;
import xr.state.ReviewId;
import xr.state.TurnNo;
import xr.state.TurnStatus;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// `xr health`: windows, trends, resolutions, regressions, the alert and unanswered questions.
class HealthTest {
    static final Instant NOW = Instant.parse("2026-11-10T12:00:00Z");
    static final Duration WEEK = Duration.ofDays(7);

    static Friction.Occurred at(Instant ts, FrictionKind kind, String harness, String detail, Optional<ReviewId> session) {
        return Friction.Occurred.of(ts, kind, Friction.Source.XR, Optional.of(harness), Optional.of("m"), session, Optional.empty(), Optional.empty(), detail);
    }

    @Test
    void countsByFingerprintKindAndHarnessAgainstThePreviousWindow(@TempDir Path dir) throws Exception {
        var s = new TestState(dir);
        var log = FrictionLog.of(s.log);
        var day = Duration.ofDays(1);
        var a = Optional.of(ReviewId.of("20261109-010101"));
        for (int i = 0; i < 3; i++) log.record(at(NOW.minus(day.multipliedBy(i + 1)), FrictionKind.USAGE_ERROR, "codex", "ask: unknown flag --x" + i, a));
        log.record(at(NOW.minus(day.multipliedBy(9)), FrictionKind.USAGE_ERROR, "codex", "ask: unknown flag --x9", Optional.empty()));
        log.record(at(NOW.minus(day.multipliedBy(2)), FrictionKind.TIMEOUT, "omp", "a review turn was killed at --max-time 45m", Optional.empty()));
        log.record(at(NOW.minus(day.multipliedBy(20)), FrictionKind.TIMEOUT, "omp", "too old for either window", Optional.empty()));
        var health = Health.of(s.history(), log.read(), NOW, WEEK);

        assertEquals(new Health.Count(4, 1), health.total());
        assertEquals(new Health.Count(3, 1), health.byKind().get("usage-error"));
        assertEquals(new Health.Count(1, 0), health.byHarness().get("omp"));
        var top = health.items().getFirst();
        assertEquals(FrictionKind.USAGE_ERROR, top.kind());
        assertEquals(new Health.Count(3, 1), top.count());
        assertEquals("up", top.count().trend());
        assertEquals("ask: unknown flag --x0", top.example().detail(), "the latest occurrence");
        assertEquals(List.of(a.get()), top.sessions());
        assertEquals(List.of(top.fingerprint()), health.alert(), "3 occurrences in the window");
        assertEquals("new", health.items().get(1).count().trend());

        @SuppressWarnings("unchecked") var json = (Map<String, Object>) toMap(health.json());
        assertEquals(7L, ((Number) json.get("days")).longValue());
        assertEquals(List.of(top.fingerprint()), json.get("alert"));
    }

    @Test
    void aResolvedFingerprintIsHiddenUntilItRecurs(@TempDir Path dir) throws Exception {
        var s = new TestState(dir);
        var log = FrictionLog.of(s.log);
        var o = at(NOW.minus(Duration.ofDays(3)), FrictionKind.LOST, "codex", "an impl turn's unit stopped with no end (unit not found)", Optional.empty());
        log.record(o);
        log.resolve(new Friction.Resolved(NOW.minus(Duration.ofDays(2)), o.fingerprint(), "abc1234", Optional.empty()));
        var hidden = Health.of(s.history(), log.read(), NOW, WEEK);
        assertTrue(hidden.items().isEmpty());
        assertEquals(1, hidden.hidden());

        log.record(at(NOW.minus(Duration.ofDays(1)), FrictionKind.LOST, "codex", "an impl turn's unit stopped with no end (unit not found)", Optional.empty()));
        var back = Health.of(s.history(), log.read(), NOW, WEEK);
        var item = back.items().getFirst();
        assertTrue(item.regressed());
        assertEquals(1, item.sinceResolved());
        assertEquals(List.of(o.fingerprint()), back.alert(), "a regression alerts at any count");
    }

    @Test
    void questionsLeftWithoutReplyPastTheThresholdAreUnansweredFriction(@TempDir Path dir) throws Exception {
        var s = new TestState(dir);
        var asked = s.start();
        s.end(asked.id(), TurnNo.FIRST, TurnStatus.QUESTION);
        var log = FrictionLog.of(s.log);
        assertTrue(Health.of(s.history(), log.read(), Instant.now(), WEEK).items().isEmpty(), "not yet past the threshold");
        var later = Health.of(s.history(), log.read(), Instant.now().plus(Health.UNANSWERED).plusSeconds(1), WEEK);
        var item = later.items().getFirst();
        assertEquals(FrictionKind.UNANSWERED_QUESTION, item.kind());
        assertEquals(List.of(asked.id()), item.sessions());
        assertEquals(Optional.of("fake"), item.example().harness());
        assertEquals("the questions of an impl turn were left without xr reply", item.example().detail());

        // a late answer keeps the occurrence in the history; a prompt one never had any
        var late = Instant.now().plus(Health.UNANSWERED).plusSeconds(5);
        s.log.append(new xr.state.Event.Answer(asked.id(), TurnNo.FIRST, late, List.of(new xr.state.Event.AnswerItem(new xr.envelope.Envelope.QuestionId("Q1"), "a")), Optional.empty()));
        assertEquals(1, Health.of(s.history(), log.read(), late.plusSeconds(60), WEEK).items().size());
        var quick = s.start();
        s.end(quick.id(), TurnNo.FIRST, TurnStatus.QUESTION);
        s.log.append(new xr.state.Event.Answer(quick.id(), TurnNo.FIRST, Instant.now(), List.of(new xr.state.Event.AnswerItem(new xr.envelope.Envelope.QuestionId("Q1"), "a")), Optional.empty()));
        var both = Health.of(s.history(), log.read(), late.plusSeconds(60), WEEK);
        assertEquals(List.of(asked.id()), both.items().getFirst().sessions(), "the prompt answer adds nothing");
    }

    static Object toMap(Map<String, Object> m) {
        return Json.parse(Json.write(m)) instanceof Json.Obj o ? plain(o) : null;
    }

    static Object plain(Json j) {
        return switch (j) {
            case Json.Obj o -> {
                var m = new java.util.LinkedHashMap<String, Object>();
                o.fields().forEach((k, v) -> m.put(k, plain(v)));
                yield m;
            }
            case Json.Arr a -> a.items().stream().map(HealthTest::plain).toList();
            case Json.Str x -> x.value();
            case Json.Num n -> (long) n.value();
            case Json.Bool b -> b.value();
            case Json.Null n -> null;
        };
    }
}
