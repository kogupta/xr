package xr.plan;

import org.junit.jupiter.api.Test;
import xr.cli.UserError;
import xr.harness.HarnessName;
import xr.state.AgentRef;
import xr.state.Event;
import xr.state.History;
import xr.state.ReviewId;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CalibrationTest {
    static final ReviewId R1 = ReviewId.of("r1");

    static final String START = """
            {"ev":"start","id":"r1","turn":1,"ts":"2026-10-01T10:00:00Z","pid":1,"log":"/l","thinking":"high","ide":"off","model":"gpt-6.1-sol",\
            "project":"/p","title":"t","runDir":"/r","kind":"review","harness":"codex"}""";

    static String verdict(int turn, String... findings) {
        var items = new ArrayList<String>();
        for (var f : findings) {
            var parts = f.split("/");
            items.add("{\"id\":\"" + parts[0] + "\",\"severity\":\"minor\",\"claim\":\"c\",\"evidence\":\"A.java:1\",\"required_change\":\"r\""
                    + (parts.length > 1 ? ",\"evidenceCheck\":\"" + parts[1] + "\"" : "") + "}");
        }
        return "{\"ev\":\"verdict\",\"id\":\"r1\",\"turn\":" + turn + ",\"ts\":\"2026-10-01T10:0" + turn + ":00Z\",\"verdict\":\"REVISE\",\"summary\":\"s\",\"findings\":["
                + String.join(",", items) + "]}";
    }

    static String label(String source, String... items) {
        var out = new ArrayList<String>();
        for (var i : items) {
            var p = i.split("[=:]");
            out.add("{\"id\":\"" + p[0] + "\",\"label\":\"" + p[1] + "\",\"basis\":\"" + p[2] + "\"}");
        }
        return "{\"ev\":\"label\",\"id\":\"r1\",\"ts\":\"2026-10-02T00:00:00Z\",\"source\":\"" + source + "\",\"items\":[" + String.join(",", out) + "]}";
    }

    static History history(String... lines) {
        var h = History.read(List.of(lines));
        assertEquals(List.of(), h.skipped());
        return h;
    }

    static final Calibration.Reviewer CODEX = new Calibration.Reviewer("review", "codex", "gpt-6.1-sol", "high");

    @Test
    void countsEachFindingOnceWithItsLatestDisposition() {
        var h = history(START,
                verdict(1, "F1/verified", "F2/bad-ref", "F3/no-ref", "F4"),
                """
                {"ev":"start","id":"r1","turn":2,"ts":"2026-10-01T11:00:00Z","pid":1,"log":"/l","thinking":"high","ide":"off"}""",
                """
                {"ev":"dispositions","id":"r1","turn":2,"items":[{"id":"F1","resolution":"rejected","reason":"x"},{"id":"F2","resolution":"rejected","reason":"y"}]}""",
                """
                {"ev":"dispositions","id":"r1","turn":3,"items":[{"id":"F1","resolution":"accepted","reason":"on second thought"}]}""",
                verdict(2, "F1/verified"));
        var row = Calibration.rows(h, Set.of()).get(CODEX);
        assertEquals(4, row.findings);
        assertEquals(2, row.checked, "no-ref and an old finding without a check are not checked");
        assertEquals(1, row.verified);
        assertEquals(1, row.accepted);
        assertEquals(1, row.rejected);
        assertEquals(0, row.independentAccepted + row.independentRejected, "dispositions never count as labels");
    }

    @Test
    void countsFixAndRejectButExcludesDeferFromDispositionCounters() {
        var h = history(START, verdict(1, "F1", "F2", "F3"), """
                {"ev":"dispositions","id":"r1","turn":2,"items":[{"id":"F1","resolution":"fix","reason":"C3"},{"id":"F2","resolution":"reject","reason":"outside scope"},{"id":"F3","resolution":"defer","reason":"later"}]}""");
        var row = Calibration.rows(h, Set.of()).get(CODEX);
        assertEquals(3, row.findings);
        assertEquals(1, row.accepted);
        assertEquals(1, row.rejected);
        assertEquals(0, row.superseded);
        assertEquals(0, row.independentAccepted + row.independentRejected);
    }

    @Test
    void outcomeCandidatesIncludeFixButExcludeRejectAndDefer() {
        var h = history(START, verdict(1, "F1", "F2", "F3"), """
                {"ev":"dispositions","id":"r1","turn":2,"items":[{"id":"F1","resolution":"fix","reason":"C3"},{"id":"F2","resolution":"reject","reason":"outside scope"},{"id":"F3","resolution":"defer","reason":"later"}]}""");
        var c = Calibration.outcomeCandidates(h);
        assertEquals(1, c.size());
        assertEquals(new FindingId("F1"), c.getFirst().key().finding());
        assertEquals(java.time.Instant.parse("2026-10-01T10:01:00Z"), c.getFirst().since());
        assertEquals(java.nio.file.Path.of("/p"), c.getFirst().project());
    }

    @Test
    void onlyIndependentLabelsFromAnotherModelCount() {
        var h = history(START, verdict(1, "F1", "F2", "F3", "F4"),
                label("claude:opus", "F1=reject:verified", "F2=accept:unverified"),
                label("claude:opus", "F1=accept:verified"), // the latest label of a source wins
                label("omp:openai-codex/gpt-6.1-sol", "F3=accept:verified"), // the reviewer's own model through another harness
                label("zcode:z/glm", "F4=reject:outcome"));
        var row = Calibration.rows(h, Set.of()).get(CODEX);
        assertEquals(1, row.independentAccepted);
        assertEquals(1, row.independentRejected);
        var opus = row.sources.get("claude:opus");
        assertEquals(1, opus.accepted);
        assertEquals(0, opus.rejected);
        assertEquals(1, opus.unverified);
        assertFalse(opus.self);
        assertTrue(row.sources.get("omp:openai-codex/gpt-6.1-sol").self);
        assertEquals(1, row.sources.get("omp:openai-codex/gpt-6.1-sol").accepted, "shown per source, not counted");
        assertTrue(row.precision().isEmpty(), "two labels are below MIN_LABELS");
    }

    @Test
    void outcomeChangedCountsAsAcceptUnlessAnAgentSaidOtherwise() {
        var h = history(START, verdict(1, "F1", "F2", "F3"), label("claude:opus", "F2=reject:verified"));
        var changed = Set.of(new Calibration.FindingKey(R1, new FindingId("F1")), new Calibration.FindingKey(R1, new FindingId("F2")));
        var row = Calibration.rows(h, changed).get(CODEX);
        assertEquals(1, row.independentAccepted);
        assertEquals(1, row.independentRejected);
        assertEquals(2, row.sources.get(Calibration.OUTCOME_SOURCE).accepted);
    }

    @Test
    void precisionNeedsThirtyIndependentLabels() {
        var ids = new ArrayList<String>();
        var labels = new ArrayList<String>();
        for (int i = 1; i <= 30; i++) {
            ids.add("F" + i);
            labels.add("F" + i + (i <= 24 ? "=accept:verified" : "=reject:verified"));
        }
        var h = history(START, verdict(1, ids.toArray(String[]::new)), label("claude:opus", labels.toArray(String[]::new)));
        assertEquals(0.8, Calibration.rows(h, Set.of()).get(CODEX).precision().orElseThrow(), 1e-9);
    }

    @Test
    void outcomeCandidatesAreTheAcceptedFindingsWithTheirVerdictTime() {
        var h = history(START, verdict(1, "F1", "F2"), """
                {"ev":"dispositions","id":"r1","turn":2,"items":[{"id":"F1","resolution":"accepted","reason":"x"},{"id":"F2","resolution":"superseded","reason":"y"}]}""");
        var c = Calibration.outcomeCandidates(h);
        assertEquals(1, c.size());
        assertEquals(new FindingId("F1"), c.getFirst().key().finding());
        assertEquals(java.time.Instant.parse("2026-10-01T10:01:00Z"), c.getFirst().since());
        assertEquals(java.nio.file.Path.of("/p"), c.getFirst().project());
    }

    @Test
    void aSessionLaunchedAsAUnitTakesItsEffortFromTheLaunchEvent() {
        var launch = """
                {"ev":"launch","id":"r1","turn":1,"ts":"2026-10-01T10:00:00Z","unit":"xr-r1-1","spec":"/r/turn-1-spec.json",\
                "specSha256":"0000000000000000000000000000000000000000000000000000000000000000","addDirs":[],"thinking":"high","ide":"off",\
                "model":"gpt-6.1-sol","project":"/p","title":"t","runDir":"/r","kind":"review","harness":"codex"}""";
        var row = Calibration.rows(history(launch, verdict(1, "F1/verified")), Set.of()).get(CODEX);
        assertNotNull(row, "the reviewer row carries the launch's effort, not -");
        assertEquals(1, row.findings);
    }

    @Test
    void labelArguments() {
        var known = Set.of(new FindingId("F1"), new FindingId("F2"));
        assertEquals(List.of(new Event.LabelItem(new FindingId("F1"), Event.Judgement.ACCEPT, Event.Basis.VERIFIED),
                        new Event.LabelItem(new FindingId("F2"), Event.Judgement.REJECT, Event.Basis.UNVERIFIED)),
                Calibration.parseLabels(List.of("F1=accept:verified", "F2=reject:unverified"), known));
        assertThrows(UserError.class, () -> Calibration.parseLabels(List.of("F9=accept:verified"), known));
        assertThrows(UserError.class, () -> Calibration.parseLabels(List.of("F1=accept"), known), "the basis is required");
        assertThrows(UserError.class, () -> Calibration.parseLabels(List.of("F1=maybe:verified"), known));
        assertThrows(UserError.class, () -> Calibration.parseLabels(List.of("F1=accept:vibes"), known));
        assertThrows(UserError.class, () -> Calibration.parseLabels(List.of("F1=accept:verified", "F1=reject:verified"), known));
        assertThrows(UserError.class, () -> Calibration.parseLabels(List.of(), known));
    }

    @Test
    void aModelMayNotLabelItsOwnFindings() {
        var reviewer = new AgentRef(HarnessName.OMP, "openai-codex/gpt-6.1-sol");
        assertThrows(UserError.class, () -> Calibration.checkNotSelf(AgentRef.parse("codex:gpt-6.1-sol"), reviewer, R1));
        assertThrows(UserError.class, () -> Calibration.checkNotSelf(AgentRef.parse("omp:openai-codex/gpt-6.1-sol"), reviewer, R1));
        assertDoesNotThrow(() -> Calibration.checkNotSelf(AgentRef.parse("claude:opus"), reviewer, R1));
        assertThrows(UserError.class, () -> AgentRef.parse("opus"));
        assertThrows(UserError.class, () -> AgentRef.parse("claude:"));
        assertThrows(UserError.class, () -> AgentRef.parse("gemini:pro"));
    }
}
