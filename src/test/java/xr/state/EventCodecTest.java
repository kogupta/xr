package xr.state;

import org.junit.jupiter.api.Test;
import xr.harness.Claude;
import xr.harness.Codex;
import xr.harness.HarnessName;
import xr.ide.Ide;
import xr.model.Effort;
import xr.plan.Disposition;
import xr.plan.EvidenceCheck;
import xr.plan.Finding;
import xr.plan.FindingId;
import xr.plan.PlanSpec;
import xr.plan.PlanVerdict;
import xr.session.Kind;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class EventCodecTest {
    static final ReviewId ID = ReviewId.of("20261110-120000");
    static final Instant T0 = Instant.parse("2026-11-10T12:00:00Z");

    static Event.Start first(Kind kind, Event.TurnSettings settings) {
        return new Event.Start(ID, TurnNo.FIRST, T0, 42, Optional.of(T0), Path.of("/s/runs/x/turn-1.jsonl"), Optional.of(List.of(Path.of("/a"))), settings,
                Optional.of(new Event.Opening(kind, "gpt-6.1-sol", Path.of("/repo"), "a title", Path.of("/s/runs/x"))));
    }

    static Finding finding(String id) {
        return new Finding(new FindingId(id), Finding.Severity.MAJOR, "claim " + id, "src/A.java:3 `x`", "change " + id);
    }

    static void roundTrips(Event e) {
        assertEquals(e, EventCodec.parse(EventCodec.render(e)), EventCodec.render(e));
    }

    @Test
    void everyEventRoundTrips() {
        roundTrips(first(new Kind.Review(new Codex(), Ide.AUTO), new Event.TurnSettings.Agent(Effort.HIGH, Ide.AUTO)));
        roundTrips(first(new Kind.Plan(new Claude(), Ide.OFF, new PlanSpec(Path.of("/p/PLAN.md"))), new Event.TurnSettings.Agent(Effort.MEDIUM, Ide.OFF)));
        roundTrips(first(new Kind.Chore(), new Event.TurnSettings.Chore()));
        roundTrips(new Event.Start(ID, new TurnNo(2), T0, 7, Optional.empty(), Path.of("/l"), Optional.empty(), new Event.TurnSettings.Agent(Effort.LOW, Ide.STRICT),
                Optional.empty()));
        roundTrips(new Event.End(ID, new TurnNo(3), T0, 124, Optional.of(new SessionId("s-1"))));
        roundTrips(new Event.End(ID, TurnNo.FIRST, T0, 0, Optional.empty()));
        roundTrips(new Event.Verdict(ID, TurnNo.FIRST, Optional.of(T0), new Event.Outcome.Valid(new PlanVerdict.Revise("s", List.of(finding("F1"), finding("F2"))),
                Map.of(new FindingId("F1"), EvidenceCheck.Result.QUOTE_MISMATCH)), Optional.of("a".repeat(64))));
        roundTrips(new Event.Verdict(ID, TurnNo.FIRST, Optional.empty(), new Event.Outcome.Valid(new PlanVerdict.Agree("fine"), Map.of()), Optional.empty()));
        roundTrips(new Event.Verdict(ID, new TurnNo(2), Optional.of(T0), new Event.Outcome.Malformed("no JSON"), Optional.empty()));
        roundTrips(new Event.Dispositions(ID, new TurnNo(2), List.of(new Disposition(new FindingId("F1"), Disposition.Resolution.SUPERSEDED, "merged into F2"))));
        roundTrips(new Event.Label(ID, T0, new AgentRef(HarnessName.CLAUDE, "opus"),
                List.of(new Event.LabelItem(new FindingId("F1"), Event.Judgement.REJECT, Event.Basis.VERIFIED))));
    }

    @Test
    void implAccessRoundTripsAndAnOldImplReadsAsEdit() {
        var full = first(new Kind.Impl(new Codex(), Ide.AUTO, Kind.Access.FULL), new Event.TurnSettings.Agent(Effort.HIGH, Ide.AUTO));
        roundTrips(full);
        assertTrue(EventCodec.render(full).contains("\"access\":\"full\""), EventCodec.render(full));
        var edit = first(new Kind.Impl(new Codex(), Ide.AUTO), new Event.TurnSettings.Agent(Effort.HIGH, Ide.AUTO));
        roundTrips(edit);
        assertFalse(EventCodec.render(edit).contains("access"), "an edit session writes the event it wrote before --access");
        var old = (Event.Start) EventCodec.parse("""
                {"ev":"start","id":"r1","turn":1,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","thinking":"high","ide":"auto","model":"m","project":"/p",\
                "title":"t","runDir":"/r","kind":"impl","harness":"claude"}""");
        assertEquals(new Kind.Impl(new Claude(), Ide.AUTO, Kind.Access.EDIT), old.opening().orElseThrow().kind());
        for (var bad : List.of("\"kind\":\"review\",\"access\":\"full\"", "\"kind\":\"impl\",\"access\":\"root\"")) {
            assertThrows(IllegalArgumentException.class, () -> EventCodec.parse("""
                    {"ev":"start","id":"r1","turn":1,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","thinking":"high","ide":"auto","model":"m","project":"/p",\
                    "title":"t","runDir":"/r","harness":"claude",""" + bad + "}"), bad);
        }
    }

    @Test
    void readsTheOldShapes() {
        // addDirs as a string, no ide (auto), the dropped loop fields, no pidStart
        var e = (Event.Start) EventCodec.parse("""
                {"ev":"start","id":"r1","turn":1,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","thinking":"medium","addDirs":"/a,/b","model":"m",\
                "project":"/p","title":"t","runDir":"/r","kind":"plan","harness":"codex","plan":"/p/PLAN.md","loop":true,"maxRounds":5}""");
        assertEquals(Optional.of(List.of(Path.of("/a"), Path.of("/b"))), e.addDirs());
        assertEquals(new Event.TurnSettings.Agent(Effort.MEDIUM, Ide.AUTO), e.settings());
        assertInstanceOf(Kind.Plan.class, e.opening().orElseThrow().kind());
        assertEquals(Optional.empty(), e.pidStart());
        var empty = (Event.Start) EventCodec.parse("""
                {"ev":"start","id":"r1","turn":2,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","thinking":"high","ide":"off","addDirs":""}""");
        assertEquals(Optional.of(List.of()), empty.addDirs());
        // no kind: a review
        var review = (Event.Start) EventCodec.parse("""
                {"ev":"start","id":"r1","turn":1,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","thinking":"high","model":"m","project":"/p","title":"t",\
                "runDir":"/r","harness":"omp"}""");
        assertInstanceOf(Kind.Review.class, review.opening().orElseThrow().kind());
        // a chore start names its harness and no thinking or ide
        var chore = (Event.Start) EventCodec.parse("""
                {"ev":"start","id":"r1","turn":1,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","model":"g","project":"/p","title":"t","runDir":"/r",\
                "kind":"chore","harness":"agy"}""");
        assertEquals(new Event.TurnSettings.Chore(), chore.settings());
        // a verdict with no ts and no evidenceCheck
        var v = (Event.Verdict) EventCodec.parse("""
                {"ev":"verdict","id":"r1","turn":1,"verdict":"BLOCKED","summary":"s","findings":[{"id":"F1","severity":"blocking","claim":"c","evidence":"e",\
                "required_change":"r"}],"planSha256":"%s"}""".formatted("0".repeat(64)));
        assertEquals(Optional.empty(), v.ts());
        assertEquals("BLOCKED", v.label());
        assertEquals(Optional.empty(), v.evidenceCheck(new FindingId("F1")));
    }

    @Test
    void renderKeepsTheVerdictFieldOrderOfOlderLines() {
        var line = """
                {"ev":"verdict","id":"r1","turn":1,"verdict":"REVISE","summary":"s","findings":[{"id":"F1","severity":"minor","claim":"c","evidence":"e",\
                "required_change":"r","evidenceCheck":"no-ref"}],"planSha256":"%s"}""".formatted("f".repeat(64));
        assertEquals(line, EventCodec.render(EventCodec.parse(line)));
    }

    @Test
    void refusesWhatTheTypesCannotHold() {
        // a turn-1 start without the session fields
        bad("""
                {"ev":"start","id":"r","turn":1,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","thinking":"high","ide":"off","harness":"omp"}""", "model");
        // a later start that names no ide, or an ide but no thinking level
        bad("""
                {"ev":"start","id":"r","turn":2,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","thinking":"high"}""", "ide");
        bad("""
                {"ev":"start","id":"r","turn":2,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","ide":"off"}""", "thinking");
        // a chore turn with a thinking level
        bad(startLine("chore", "agy", ",\"thinking\":\"high\""), "chore");
        // an ide mode the harness refuses
        bad(startLine("review", "codex", ",\"thinking\":\"high\",\"ide\":\"strict\""), "codex");
        bad(startLine("review", "zcode", ",\"thinking\":\"high\",\"ide\":\"require\""), "zcode");
        // agy runs no agent sessions; a plan needs its plan file
        bad(startLine("review", "agy", ",\"thinking\":\"high\""), "agy");
        bad(startLine("plan", "claude", ",\"thinking\":\"high\""), "plan file");
        bad(startLine("review", "nope", ",\"thinking\":\"high\""), "unknown harness");
        bad(startLine("review", "omp", ",\"thinking\":\"galaxy\""), "thinking");
        bad(startLine("audit", "omp", ",\"thinking\":\"high\""), "unknown kind");
        // ids, turn numbers, timestamps
        bad("""
                {"ev":"end","id":"a b","turn":1,"ts":"2026-10-01T10:00:00Z","exit":0}""", "review id");
        bad("""
                {"ev":"end","id":"r","turn":0,"ts":"2026-10-01T10:00:00Z","exit":0}""", "turn");
        bad("""
                {"ev":"end","id":"r","turn":1.5,"ts":"2026-10-01T10:00:00Z","exit":0}""", "turn");
        bad("""
                {"ev":"end","id":"r","turn":1,"ts":"yesterday","exit":0}""", "timestamp");
        bad("""
                {"ev":"end","id":"r","turn":1,"ts":"2026-10-01T10:00:00Z","exit":0,"session":""}""", "session");
        // verdicts: the schema plus the event fields, nothing else
        bad("""
                {"ev":"verdict","id":"r","turn":1,"verdict":"AGREE","summary":"s","findings":[],"extra":1}""", "extra");
        bad("""
                {"ev":"verdict","id":"r","turn":1,"verdict":"AGREE","summary":"s","findings":[],"planSha256":"xyz"}""", "sha-256");
        bad("""
                {"ev":"verdict","id":"r","turn":1,"verdict":"REVISE","summary":"s","findings":[{"id":"F1","severity":"minor","claim":"c","evidence":"e",\
                "required_change":"r","evidenceCheck":"maybe"}]}""", "evidenceCheck");
        bad("""
                {"ev":"verdict","id":"r","turn":1,"verdict":"MALFORMED"}""", "error");
        // dispositions and labels: known values, unique ids, never empty
        bad("""
                {"ev":"dispositions","id":"r","turn":2,"items":[]}""", "at least one");
        bad("""
                {"ev":"dispositions","id":"r","turn":2,"items":[{"id":"F1","resolution":"maybe","reason":"x"}]}""", "resolution");
        bad("""
                {"ev":"dispositions","id":"r","turn":2,"items":[{"id":"F1","resolution":"accepted","reason":" "}]}""", "reason");
        bad("""
                {"ev":"label","id":"r","ts":"2026-10-01T10:00:00Z","source":"user","items":[{"id":"F1","label":"accept","basis":"verified"}]}""", "source");
        bad("""
                {"ev":"label","id":"r","ts":"2026-10-01T10:00:00Z","source":"claude:opus","items":[{"id":"F1","label":"accept","basis":"vibes"}]}""", "basis");
        bad("""
                {"ev":"label","id":"r","ts":"2026-10-01T10:00:00Z","source":"claude:opus","items":[{"id":"F1","label":"accept","basis":"verified"},\
                {"id":"F1","label":"reject","basis":"verified"}]}""", "twice");
        // unknown events and lines that are not JSON objects
        bad("""
                {"ev":"rename","id":"r"}""", "unknown event");
        bad("[1,2]", "not a JSON object");
        bad("{\"ev\":\"end\",\"id\":\"r\",\"tu", "not a JSON object");
    }

    @Test
    void constructorsHoldTheSameRules() {
        var agent = new Event.TurnSettings.Agent(Effort.HIGH, Ide.AUTO);
        assertThrows(IllegalArgumentException.class, () -> first(new Kind.Chore(), agent));
        assertThrows(IllegalArgumentException.class, () -> first(new Kind.Review(new Codex(), Ide.OFF), agent), "turn-1 ide differs from the kind's");
        assertThrows(IllegalArgumentException.class, () -> new Event.Start(ID, new TurnNo(2), T0, 1, Optional.empty(), Path.of("/l"), Optional.empty(), agent,
                first(new Kind.Chore(), new Event.TurnSettings.Chore()).opening()));
        assertThrows(IllegalArgumentException.class, () -> new Event.Outcome.Valid(new PlanVerdict.Agree("s"), Map.of(new FindingId("F1"), EvidenceCheck.Result.VERIFIED)));
        assertThrows(IllegalArgumentException.class, () -> new Event.Label(ID, T0, new AgentRef(HarnessName.CLAUDE, "opus"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Event.Verdict(ID, TurnNo.FIRST, Optional.empty(), new Event.Outcome.Malformed("x"), Optional.of("abc")));
    }

    static String startLine(String kind, String harness, String extra) {
        return "{\"ev\":\"start\",\"id\":\"r\",\"turn\":1,\"ts\":\"2026-10-01T10:00:00Z\",\"pid\":1,\"log\":\"/l\",\"model\":\"m\",\"project\":\"/p\",\"title\":\"t\","
                + "\"runDir\":\"/r\",\"kind\":\"" + kind + "\",\"harness\":\"" + harness + "\"" + extra + "}";
    }

    static void bad(String line, String why) {
        var e = assertThrows(RuntimeException.class, () -> EventCodec.parse(line), line);
        assertTrue(e.getMessage().contains(why), "'" + e.getMessage() + "' should mention '" + why + "'");
    }
}
