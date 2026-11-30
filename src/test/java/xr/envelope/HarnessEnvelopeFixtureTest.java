package xr.envelope;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import xr.harness.HarnessName;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/// A first turn that asks a question and the resumed turn that finishes, per harness, in each harness's turn-log format (fixtures/envelope/<harness>/turn-1.jsonl and turn-2.jsonl), read through the harness parser and the envelope reader the supervisor uses. claude and codex deliver the envelope as structured output, the others as the last fenced json block.
///
/// These logs follow the recorded formats of fixtures/claude and fixtures/codex and the parsers of omp, agy and zcode; they were written by hand, not recorded from model runs, because the tests may not launch models.
class HarnessEnvelopeFixtureTest {
    @ParameterizedTest
    @CsvSource({
            "claude, plan, 11111111-2222-4333-8444-555555555555",
            "codex, review, 0199aaaa-bbbb-7ccc-8ddd-eeeeeeeeeeee",
            "omp, impl, omp-session-1",
            "agy, chore, agy-conv-1",
            "agy, impl, agy-conv-1",
            "zcode, review, zcode-sess-1",
    })
    void firstTurnAsksAndTheResumedTurnIsDone(String harness, String kind, String session) throws Exception {
        var dir = Path.of(HarnessEnvelopeFixtureTest.class.getResource("/fixtures/envelope/" + harness + "/turn-1.jsonl").toURI()).getParent();
        var h = HarnessName.parse(harness).harness();
        var expect = kind.equals("plan") || kind.equals("review") ? Envelope.Expect.VERDICT : Envelope.Expect.REPORT;

        var first = h.parse(dir, 1);
        assertEquals(java.util.Optional.of(session), first.sessionId());
        var asked = assertInstanceOf(Envelope.Reading.Valid.class, Envelope.read(first, expect)).envelope();
        assertEquals(Envelope.Status.QUESTION, asked.status());
        assertEquals("Q1", ((Envelope.Question) asked).questions().getFirst().id().value());

        var resumed = h.parse(dir, 2);
        assertEquals(java.util.Optional.of(session), resumed.sessionId());
        var done = assertInstanceOf(Envelope.Reading.Valid.class, Envelope.read(resumed, expect)).envelope();
        assertEquals(Envelope.Status.DONE, done.status());
        assertEquals(expect == Envelope.Expect.VERDICT, done.verdict().isPresent());
    }
}
