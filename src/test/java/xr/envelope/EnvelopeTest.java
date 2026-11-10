package xr.envelope;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import xr.json.Json;
import xr.plan.PlanVerdict;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// One fixture per cell of the envelope matrix (fixtures/envelope/matrix), valid and invalid, plus the legacy bare-verdict shape.
class EnvelopeTest {
    static String fixture(String name) throws Exception {
        return Files.readString(Path.of(EnvelopeTest.class.getResource("/fixtures/envelope/matrix/" + name).toURI()));
    }

    static Envelope.Expect expect(String kind) {
        return switch (kind) {
            case "plan", "review" -> Envelope.Expect.VERDICT;
            default -> Envelope.Expect.REPORT;
        };
    }

    @ParameterizedTest(name = "{0} on {1}")
    @CsvSource(delimiter = '|', value = {
            "done-verdict.json | plan | done",
            "done-verdict.json | review | done",
            "done-report.json | impl | done",
            "done-report.json | chore | done",
            "question.json | plan | question",
            "question.json | impl | question",
            "blocked.json | review | blocked",
            "blocked.json | chore | blocked",
            "failed.json | plan | failed",
            "failed.json | impl | failed",
            "failed-with-report.json | impl | failed",
            "legacy-bare-verdict.json | plan | done",
            "legacy-bare-verdict.json | review | done",
            "fenced-done.md | impl | done",
    })
    void validCells(String file, String kind, String status) throws Exception {
        var e = Envelope.parse(fixture(file), expect(kind));
        assertEquals(status, e.status().key());
        assertFalse(e.summary().isBlank());
        // what xr saves as turn-<n>-envelope.json reads back to the same envelope
        assertEquals(e, Envelope.parse(Json.write(Envelope.toJson(e)), expect(kind)));
    }

    @ParameterizedTest(name = "{0} on {1}")
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "done-no-summary.json | plan | field 'summary' is missing",
            "done-no-verdict.json | review | status done with no verdict",
            "done-no-report.json | impl | status done with no report",
            "done-verdict-on-impl.json | impl | a verdict on an impl or chore turn",
            "done-report-on-review.json | review | a report on a plan or review turn",
            "done-with-questions.json | plan | questions with status done",
            "done-with-blocked.json | plan | 'blocked' with status done",
            "question-no-summary.json | plan | field 'summary' is missing",
            "question-with-verdict.json | plan | a verdict with status question",
            "question-with-report.json | impl | a report with status question",
            "question-empty.json | impl | status question with no questions",
            "question-missing.json | impl | status question with no questions",
            "question-duplicate-ids.json | impl | question id Q1 appears twice",
            "question-with-blocked.json | impl | 'blocked' with status question",
            "blocked-no-summary.json | impl | field 'summary' is missing",
            "blocked-with-verdict.json | review | a verdict with status blocked",
            "blocked-with-report.json | impl | a report with status blocked",
            "blocked-with-questions.json | impl | questions with status blocked",
            "blocked-missing.json | impl | status blocked with no 'blocked'",
            "blocked-bad-reason.json | impl | unknown blocked.reason 'tired'",
            "failed-no-summary.json | impl | field 'summary' is missing",
            "failed-with-verdict.json | plan | a verdict with status failed",
            "failed-with-report.json | review | a report on a plan or review turn",
            "failed-with-questions.json | impl | questions with status failed",
            "failed-with-blocked.json | impl | 'blocked' with status failed",
            "unknown-status.json | impl | unknown status 'paused'",
            "extra-field.json | impl | a field the schema does not allow: 'mood'",
            "legacy-bare-verdict.json | impl | an impl or chore turn ends with an envelope",
            "legacy-bare-verdict.json | chore | an impl or chore turn ends with an envelope",
    })
    void malformedCells(String file, String kind, String why) throws Exception {
        var e = assertThrows(MalformedEnvelope.class, () -> Envelope.parse(fixture(file), expect(kind)));
        assertTrue(e.getMessage().contains(why), "'" + e.getMessage() + "' should mention '" + why + "'");
    }

    @Test
    void payloadsReadIntoTheRecords() throws Exception {
        var q = (Envelope.Question) Envelope.parse(fixture("question.json"), Envelope.Expect.REPORT);
        assertEquals(List.of(new Envelope.Ask(new Envelope.QuestionId("Q1"), "Which table?", List.of("a", "b"), Optional.of("step 2"))), q.questions());
        var b = (Envelope.Blocked) Envelope.parse(fixture("blocked.json"), Envelope.Expect.REPORT);
        assertEquals(new Envelope.Blocker(Envelope.Reason.AUTH, "codex login expired"), b.blocker());
        var done = (Envelope.Done) Envelope.parse(fixture("done-report.json"), Envelope.Expect.REPORT);
        assertEquals(new Envelope.Report(List.of("src/A.java"), Optional.empty()), done.payload());
        var verdict = Envelope.parse(fixture("done-verdict.json"), Envelope.Expect.VERDICT).verdict().orElseThrow();
        assertEquals(PlanVerdict.Decision.REVISE, verdict.decision());
    }

    @Test
    void structuredOutputWinsOverText() {
        var structured = Json.parse("{\"status\":\"failed\",\"summary\":\"gave up\",\"verdict\":null,\"questions\":null,\"blocked\":null,\"report\":null}");
        assertEquals(Envelope.Status.FAILED, Envelope.parse("prose", Optional.of(structured), Envelope.Expect.VERDICT).status());
        assertThrows(MalformedEnvelope.class, () -> Envelope.parse("prose", Optional.of(new Json.Str("x")), Envelope.Expect.VERDICT));
        assertThrows(MalformedEnvelope.class, () -> Envelope.parse("no json here", Envelope.Expect.VERDICT));
    }

    @Test
    void questionIdsFitTheReplyCommand() {
        assertThrows(MalformedEnvelope.class, () -> new Envelope.QuestionId("Q 1"));
        assertThrows(MalformedEnvelope.class, () -> new Envelope.QuestionId("Q1=x"));
        assertEquals("Q-2.b_c", new Envelope.QuestionId("Q-2.b_c").value());
        // xr reply would read these as flags, leaving the question unanswerable
        assertThrows(MalformedEnvelope.class, () -> new Envelope.QuestionId("--Q1"));
        assertThrows(MalformedEnvelope.class, () -> new Envelope.QuestionId("-Q1"));
        for (var id : java.util.List.of("Q1", "1", "Q-2.b_c", "a--b")) {
            var f = xr.cli.Flags.parse(java.util.List.of("r1", new Envelope.QuestionId(id).value() + "=yes"), "turn");
            assertEquals(java.util.List.of("r1", id + "=yes"), f.positional(), id + " reaches xr reply as an answer");
        }
    }
}
