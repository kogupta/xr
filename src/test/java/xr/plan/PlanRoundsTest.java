package xr.plan;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import xr.cli.UserError;
import xr.json.Json;
import xr.session.Kind;
import xr.session.Review;
import xr.session.TurnResult;
import xr.state.Event;
import xr.state.History;
import xr.state.TurnNo;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// The dispositions fixtures: a state directory with a codex and a claude plan session, each at a REVISE with F1 and F2 open, and `ask` messages that answer them.
class PlanRoundsTest {
    @TempDir
    Path tmp;
    History history;
    Path plan;

    static Path fixtures() throws URISyntaxException {
        return Path.of(PlanRoundsTest.class.getResource("/fixtures/dispositions").toURI());
    }

    static String message(String name) throws Exception {
        return Files.readString(fixtures().resolve(name));
    }

    @BeforeEach
    void state() throws Exception {
        plan = Files.writeString(tmp.resolve("PLAN.md"), "1. create the table\n2. fill it\n");
        var repo = Files.createDirectories(tmp.resolve("repo"));
        var lines = Files.readAllLines(fixtures().resolve("state/xr/reviews.jsonl")).stream()
                .map(l -> l.replace("__STATE__", tmp.resolve("state").toString()).replace("__REPO__", repo.toString()).replace("__PLAN__", plan.toString()))
                .toList();
        history = History.read(lines);
        assertEquals(List.of(), history.skipped());
    }

    Review session(String id) {
        return history.find(Optional.of(id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"20261001-100000", "20261001-110000"})
    void okAnswersEveryOpenFinding(String id) throws Exception {
        var review = session(id);
        var spec = ((Kind.Plan) review.kind()).spec();
        var found = PlanRounds.planDispositions(history, review, spec, message("ok.md"));
        assertEquals(List.of(new Disposition(new FindingId("F1"), Disposition.Resolution.ACCEPTED, "swap steps 2 and 3"),
                new Disposition(new FindingId("F2"), Disposition.Resolution.REJECTED, "the criterion is covered by the test named in step 5")), found);
    }

    @ParameterizedTest
    @CsvSource({"accepted, true", "fix, true", "defer, false", "reject, false"})
    void unchangedPlanWarnsForAcceptedAndFix(String resolution, boolean warns) throws Exception {
        var sha = xr.chore.Chore.sha256(Files.readAllBytes(plan));
        var lines = Files.readAllLines(fixtures().resolve("state/xr/reviews.jsonl")).stream()
                .map(l -> l.replace("__STATE__", tmp.resolve("state").toString()).replace("__REPO__", tmp.resolve("repo").toString())
                        .replace("__PLAN__", plan.toString()).replace("0".repeat(64), sha))
                .toList();
        var unchanged = History.read(lines);
        assertEquals(List.of(), unchanged.skipped());
        var review = unchanged.find(Optional.of("20261001-100000"));
        var spec = ((Kind.Plan) review.kind()).spec();
        var err = new java.io.ByteArrayOutputStream();
        var previous = System.err;
        try (var capture = new java.io.PrintStream(err)) {
            System.setErr(capture);
            PlanRounds.planDispositions(unchanged, review, spec, "## Dispositions\nF1: " + resolution + " - protects C3\nF2: defer - later\n");
        } finally {
            System.setErr(previous);
        }
        assertEquals(warns ? "xr: warning: a finding is accepted but " + plan + " is unchanged since round 1; check that the plan was revised" + System.lineSeparator() : "", err.toString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "missing-id.md | no disposition for open finding F2",
            "bad-resolution.md | unknown resolution 'maybe' for F1",
            "unknown-id.md | F9 is not an open finding (open: F1, F2)",
    })
    void refusedBeforeAnyTurn(String file, String why) throws Exception {
        var review = session("20261001-100000");
        var spec = ((Kind.Plan) review.kind()).spec();
        var e = assertThrows(UserError.class, () -> PlanRounds.planDispositions(history, review, spec, message(file)));
        assertTrue(e.getMessage().startsWith(why), e.getMessage());
    }

    @Test
    void dispositionLineRules() {
        var open = List.of(new FindingId("F1"));
        assertEquals(List.of(), PlanRounds.dispositions("no section", List.of()));
        assertThrows(UserError.class, () -> PlanRounds.dispositions("no section", open));
        assertThrows(UserError.class, () -> PlanRounds.dispositions("## Dispositions\nF1: accepted\n", open), "no reason");
        assertThrows(UserError.class, () -> PlanRounds.dispositions("## Dispositions\nF1: accepted -   \n", open), "blank reason");
        assertThrows(UserError.class, () -> PlanRounds.dispositions("## Dispositions\nF1: accepted - a\nF1: rejected - b\n", open), "twice");
        assertThrows(UserError.class, () -> PlanRounds.dispositions("## Dispositions\njust prose\n", open));
        assertEquals(1, PlanRounds.dispositions("## Dispositions\n- F1: superseded - by F3\n", open).size(), "a list bullet is fine");
    }

    @Test
    void aReviewRequiresDispositionsForEveryOpenFinding() {
        var review = session("20261001-100000");
        assertThrows(UserError.class, () -> PlanRounds.reviewDispositions(history, review, "Please look at the tests too."));
        assertThrows(UserError.class, () -> PlanRounds.reviewDispositions(history, review, "## Dispositions\nF1: accepted - done\n"));
        assertEquals(2, PlanRounds.reviewDispositions(history, review, "## Dispositions\nF1: accepted - done\nF2: rejected - covered\n").size());
    }

    @Test
    void verdictEventChecksEvidenceAndKeepsMalformedAnswers() throws IOException {
        var review = session("20261001-100000");
        Files.writeString(review.project().resolve("A.java"), "class A {\n  int x;\n  void f() { x++; }\n}\n");
        var answer = "```json\n{\"verdict\":\"REVISE\",\"summary\":\"s\",\"findings\":[{\"id\":\"F1\",\"severity\":\"minor\",\"claim\":\"c\","
                + "\"evidence\":\"A.java:3 `void f() { x++; }`\",\"required_change\":\"r\"},{\"id\":\"F2\",\"severity\":\"minor\",\"claim\":\"c\","
                + "\"evidence\":\"the plan\",\"required_change\":\"r\"}]}\n```";
        var now = Instant.parse("2026-11-10T00:00:00Z");
        var ev = PlanRounds.verdictEvent(review, new TurnNo(2), new TurnResult(Optional.empty(), answer, List.of()), Optional.empty(), now).orElseThrow();
        assertEquals(Optional.of(now), ev.ts());
        assertEquals(Optional.of(EvidenceCheck.Result.VERIFIED), ev.evidenceCheck(new FindingId("F1")));
        assertEquals(Optional.of(EvidenceCheck.Result.NO_REF), ev.evidenceCheck(new FindingId("F2")));

        // structured output wins over the text
        var structured = Json.parse("{\"verdict\":\"AGREE\",\"summary\":\"ok\",\"findings\":[]}");
        var agree = PlanRounds.verdictEvent(review, new TurnNo(2), new TurnResult(Optional.empty(), "prose", List.of(), Optional.of(structured)),
                Optional.empty(), now).orElseThrow();
        assertEquals("AGREE", agree.label());

        var bad = PlanRounds.verdictEvent(review, new TurnNo(2), new TurnResult(Optional.empty(), "no block", List.of()), Optional.of("0".repeat(64)), now)
                .orElseThrow();
        assertInstanceOf(Event.Outcome.Malformed.class, bad.outcome());
        assertEquals(List.of(), bad.findings());
    }

    /// Both output shapes read through the same consumer: the legacy bare verdict above, and the envelope here. A turn that asks, is blocked or failed records no verdict.
    @Test
    void verdictEventReadsTheEnvelope() {
        var review = session("20261001-100000");
        var now = Instant.parse("2026-11-10T00:00:00Z");
        var done = "```json\n{\"status\":\"done\",\"summary\":\"s\",\"verdict\":{\"verdict\":\"AGREE\",\"summary\":\"ok\",\"findings\":[]},"
                + "\"questions\":null,\"blocked\":null,\"report\":null}\n```";
        assertEquals("AGREE", PlanRounds.verdictEvent(review, new TurnNo(2), new TurnResult(Optional.empty(), done, List.of()), Optional.empty(), now)
                .orElseThrow().label());
        for (var other : List.of("{\"status\":\"question\",\"summary\":\"s\",\"questions\":[{\"id\":\"Q1\",\"question\":\"which?\"}]}",
                "{\"status\":\"blocked\",\"summary\":\"s\",\"blocked\":{\"reason\":\"auth\",\"detail\":\"d\"}}",
                "{\"status\":\"failed\",\"summary\":\"s\"}")) {
            assertEquals(Optional.empty(), PlanRounds.verdictEvent(review, new TurnNo(2), new TurnResult(Optional.empty(), other, List.of()), Optional.empty(), now),
                    other);
        }
        var noVerdict = "{\"status\":\"done\",\"summary\":\"s\"}";
        assertEquals("MALFORMED", PlanRounds.verdictEvent(review, new TurnNo(2), new TurnResult(Optional.empty(), noVerdict, List.of()), Optional.empty(), now)
                .orElseThrow().label());
    }
}
