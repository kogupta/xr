package xr.state;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.cli.UserError;
import xr.ide.Ide;
import xr.model.Effort;
import xr.plan.FindingId;
import xr.session.Kind;
import xr.session.Turn;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class HistoryTest {
    static final String START_1 = """
            {"ev":"start","id":"r1","turn":1,"ts":"2026-10-01T10:00:00Z","pid":999999999,"log":"/l1","thinking":"medium","ide":"auto","addDirs":["/a"],\
            "model":"gpt-6.1-sol","project":"/p","title":"first","runDir":"/r1","kind":"review","harness":"codex"}""";
    static final String END_1 = """
            {"ev":"end","id":"r1","turn":1,"ts":"2026-10-01T10:05:00Z","exit":0,"session":"thread-1"}""";
    static final String VERDICT_1 = """
            {"ev":"verdict","id":"r1","turn":1,"verdict":"REVISE","summary":"s","findings":[{"id":"F1","severity":"major","claim":"c","evidence":"e",\
            "required_change":"r"}]}""";
    static final String START_2 = """
            {"ev":"start","id":"r1","turn":2,"ts":"2026-10-01T11:00:00Z","pid":999999999,"log":"/l2","thinking":"high","ide":"off","addDirs":["/a","/b"]}""";
    static final String MALFORMED_2 = """
            {"ev":"verdict","id":"r1","turn":2,"ts":"2026-10-01T11:10:00Z","verdict":"MALFORMED","error":"no JSON"}""";
    static final String END_2 = """
            {"ev":"end","id":"r1","turn":2,"ts":"2026-10-01T11:10:00Z","exit":3}""";

    @Test
    void foldsSessionsAndTurns() {
        var h = History.read(List.of(START_1, END_1, VERDICT_1, START_2, MALFORMED_2, END_2));
        assertEquals(List.of(), h.skipped());
        var r = h.find(Optional.of("r1"));
        assertEquals(Path.of("/p"), r.project());
        assertEquals(Optional.of(new SessionId("thread-1")), r.session());
        assertEquals(List.of(Path.of("/a"), Path.of("/b")), r.addDirs());
        // the ide mode of the latest start is the session's
        assertEquals(new Kind.Review(new xr.harness.Codex(), Ide.OFF), r.kind());
        assertEquals(2, r.turns().size());
        assertEquals(Turn.Status.DONE, r.turns().get(0).status());
        assertEquals(Turn.Status.FAILED, r.turns().get(1).status());
        assertEquals(Optional.of(Effort.HIGH), r.turns().get(1).thinking());
        assertEquals(new TurnNo(3), r.nextTurn());
        assertSame(r, h.find(Optional.empty()));
        assertSame(r, h.find(Optional.of("last")));
    }

    @Test
    void laterTurnsKeepTheImplAccess() {
        var start = """
                {"ev":"start","id":"r1","turn":1,"ts":"2026-10-01T10:00:00Z","pid":999999999,"log":"/l1","thinking":"medium","ide":"auto","addDirs":[],\
                "model":"gpt-6.1-sol","project":"/p","title":"lane","runDir":"/r1","kind":"impl","harness":"codex","access":"full"}""";
        var h = History.read(List.of(start, END_1, START_2, END_2));
        assertEquals(List.of(), h.skipped());
        // turn 2 changes the ide mode; the access stays the session's
        assertEquals(new Kind.Impl(new xr.harness.Codex(), Ide.OFF, Kind.Access.FULL), h.find(Optional.of("r1")).kind());
    }

    @Test
    void verdictsAndTheirTimes() {
        var h = History.read(List.of(START_1, END_1, VERDICT_1, START_2, MALFORMED_2, END_2));
        var id = ReviewId.of("r1");
        assertEquals(List.of("REVISE", "MALFORMED"), h.verdicts(id).stream().map(Event.Verdict::label).toList());
        var open = h.lastValidVerdict(id).orElseThrow();
        assertEquals(TurnNo.FIRST, open.turn());
        assertEquals(List.of(new FindingId("F1")), open.findings().stream().map(xr.plan.Finding::id).toList());
        // no ts on the old verdict: the end of its turn stands in
        assertEquals(Optional.of(Instant.parse("2026-10-01T10:05:00Z")), h.verdictTime(open));
        assertEquals(Optional.of(Instant.parse("2026-10-01T11:10:00Z")), h.verdictTime(h.verdicts(id).getLast()));
        assertEquals("codex:gpt-6.1-sol", h.opening(id).orElseThrow().reviewer().key());
    }

    @Test
    void skipsAndCountsWhatDoesNotFit() {
        var chore = """
                {"ev":"start","id":"c1","turn":1,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","model":"g","project":"/p","title":"t","runDir":"/r",\
                "kind":"chore","harness":"agy"}""";
        var agentTurnOnChore = """
                {"ev":"start","id":"c1","turn":2,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","thinking":"high","ide":"off"}""";
        var orphan = """
                {"ev":"start","id":"ghost","turn":2,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","thinking":"high","ide":"off"}""";
        var strictOnCodex = """
                {"ev":"start","id":"r1","turn":3,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","thinking":"high","ide":"strict"}""";
        var h = History.read(List.of(START_1, "", "not json", chore, agentTurnOnChore, orphan, "{\"ev\":\"future\",\"id\":\"r1\"}", strictOnCodex, END_1));
        assertEquals(List.of(3, 5, 6, 7, 8), h.skipped().stream().map(History.Skipped::line).toList(), h.skipped().toString());
        assertEquals(1, h.find(Optional.of("c1")).turns().size());
        assertEquals(1, h.find(Optional.of("r1")).turns().size());
        assertFalse(h.reviews().containsKey(ReviewId.of("ghost")));
        // skipped starts are not events either
        assertEquals(3, h.events().size());
        var warning = new StateLog(Path.of("/s/reviews.jsonl")).warning(h).orElseThrow();
        assertTrue(warning.startsWith("xr: skipped 5 unreadable line(s) of /s/reviews.jsonl: line 3 (not a JSON object), line 5 ("), warning);
        assertTrue(warning.endsWith(", ..."), warning);
    }

    @Test
    void findNamesWhatIsMissing() {
        assertThrows(UserError.class, () -> History.read(List.of()).find(Optional.empty()));
        var h = History.read(List.of(START_1));
        assertThrows(UserError.class, () -> h.find(Optional.of("nope")));
        assertThrows(UserError.class, () -> h.find(Optional.of("not an id")));
    }

    @Test
    void appendThenReadGivesTheSameEvents(@TempDir Path dir) throws IOException {
        var log = StateLog.in(dir.resolve("xr"));
        var events = History.read(List.of(START_1, END_1, VERDICT_1, START_2, MALFORMED_2, END_2)).events();
        for (var e : events) log.append(e);
        assertEquals(events, log.read().events());
        assertEquals(6, Files.readAllLines(log.file()).size());
    }
}
