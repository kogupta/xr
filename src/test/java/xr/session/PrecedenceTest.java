package xr.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.harness.Fake;
import xr.harness.HarnessName;
import xr.ide.Ide;
import xr.state.Event;
import xr.state.ReviewId;
import xr.state.TurnNo;
import xr.state.TurnStatus;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// The terminal status precedence the supervisor applies once (PostProcess): timeout; a non-zero harness exit, harness-failed when the log shows the harness never started, else failed; a missing or malformed envelope; the envelope's own status; done. Turn logs are in omp's format, which the fake harness writes.
class PrecedenceTest {
    @TempDir
    Path run;

    static final String SESSION = "{\"type\":\"session\",\"id\":\"s1\"}";

    static String answer(String text) {
        return "{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":" + xr.json.Json.quote(text) + "}]}}";
    }

    static final String REVISE = "{\"status\":\"done\",\"summary\":\"s\",\"verdict\":{\"verdict\":\"REVISE\",\"summary\":\"v\",\"findings\":[{\"id\":\"F1\","
            + "\"severity\":\"minor\",\"claim\":\"c\",\"evidence\":\"e\",\"required_change\":\"r\"}]}}";

    Review review(Kind kind) {
        return new Review(ReviewId.of("r1"), kind, "/script.json", run, List.of(), "t", run, Optional.empty(), new ArrayList<>());
    }

    TurnFile spec() {
        return new TurnFile(Kind.Name.REVIEW, HarnessName.FAKE, Optional.empty(), Optional.of(Ide.OFF), Optional.empty(), "/script.json", Optional.empty(), Ide.Nav.NONE, run, "t", run,
                List.of(), Duration.ofMinutes(1), Duration.ofMinutes(1), run.resolve("turn-1-message.md"), List.of("x"), Optional.empty(), Optional.empty());
    }

    PostProcess.Finish finish(Kind kind, int exit, boolean killed, String... lines) throws Exception {
        Files.writeString(run.resolve("turn-1.jsonl"), lines.length == 0 ? "" : String.join("\n", lines) + "\n");
        return PostProcess.finish(review(kind), TurnNo.FIRST, spec(), exit, killed);
    }

    static final Kind REVIEW = new Kind.Review(new Fake(), Ide.OFF);
    static final Kind IMPL = new Kind.Impl(new Fake(), Ide.OFF);

    @Test
    void timeoutComesFirst() throws Exception {
        var f = finish(REVIEW, 124, true, SESSION, answer(REVISE));
        assertEquals(TurnStatus.TIMEOUT, f.status());
        assertEquals(Optional.empty(), f.verdict());
    }

    @Test
    void aNonZeroExitIsHarnessFailedOnlyWhenTheHarnessNeverStarted() throws Exception {
        assertEquals(TurnStatus.HARNESS_FAILED, finish(REVIEW, 2, false).status());
        assertEquals(TurnStatus.HARNESS_FAILED, finish(REVIEW, 2, false, "not json at all").status());
        var started = finish(REVIEW, 2, false, SESSION);
        assertEquals(TurnStatus.FAILED, started.status());
        assertEquals(2, started.exit(), "the harness code is kept in end.exit");
        // any event the parser reads shows the harness ran, even one it extracts nothing from
        assertEquals(TurnStatus.FAILED, finish(REVIEW, 2, false, "{\"type\":\"error\",\"message\":\"rate limited\"}").status());
        assertEquals(TurnStatus.FAILED, finish(REVIEW, 2, false, "{\"type\":\"turn_start\"}", "not json").status());
        // a complete done envelope does not make a non-zero exit done
        assertEquals(TurnStatus.FAILED, finish(REVIEW, 1, false, SESSION, answer(REVISE)).status());
    }

    @Test
    void thenTheEnvelope() throws Exception {
        var malformed = finish(REVIEW, 0, false, SESSION, answer("no envelope here"));
        assertEquals(TurnStatus.MALFORMED, malformed.status());
        assertEquals("MALFORMED", malformed.verdict().orElseThrow().label(), "a review keeps its malformed verdict event");
        assertEquals(TurnStatus.QUESTION, finish(REVIEW, 0, false, SESSION, answer("{\"status\":\"question\",\"summary\":\"s\",\"questions\":[{\"id\":\"Q1\",\"question\":\"q\"}]}")).status());
        assertEquals(TurnStatus.BLOCKED, finish(REVIEW, 0, false, SESSION, answer("{\"status\":\"blocked\",\"summary\":\"s\",\"blocked\":{\"reason\":\"auth\",\"detail\":\"d\"}}")).status());
        var failed = finish(IMPL, 0, false, SESSION, answer("{\"status\":\"failed\",\"summary\":\"s\"}"));
        assertEquals(TurnStatus.FAILED, failed.status());
        assertTrue(failed.envelope().isPresent());

        var done = finish(REVIEW, 0, false, SESSION, answer(REVISE));
        assertEquals(TurnStatus.DONE, done.status());
        assertEquals("REVISE", done.verdict().orElseThrow().label());
        assertEquals(Optional.of(new xr.state.SessionId("s1")), done.session());
        var events = done.events(review(REVIEW), TurnNo.FIRST, false);
        assertInstanceOf(Event.Verdict.class, events.getFirst());
        assertInstanceOf(Event.End.class, events.getLast(), "the verdict and the end are one decision, end last");

        assertEquals(TurnStatus.DONE, finish(IMPL, 0, false, SESSION,
                answer("{\"status\":\"done\",\"summary\":\"s\",\"report\":{\"files_modified\":[],\"report_path\":null}}")).status());
        assertEquals(TurnStatus.MALFORMED, finish(IMPL, 0, false, SESSION, answer(REVISE)).status(), "a verdict on an impl turn");
    }
}
