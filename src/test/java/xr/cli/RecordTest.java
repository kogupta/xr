package xr.cli;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.json.Json;
import xr.state.StateLog;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/// `xr record` of Claude Code subagent reports, `xr list --json`, and `xr envelope-check -`.
class RecordTest {
    static final String REVIEW = """
            Looked at the change.

            ```json
            {"status": "done", "summary": "one gap", "verdict": {"verdict": "REVISE", "summary": "one gap", "findings": [{"id": "F1", "severity": "major", "claim": "c", "evidence": "A.java:1 `class A`", "required_change": "r"}]}, "questions": null, "blocked": null, "report": null}
            ```
            """;
    static final String QUESTION = """
            ```json
            {"status": "question", "summary": "half", "questions": [{"id": "Q1", "question": "Which?", "options": null, "blocks": null}]}
            ```
            """;

    @TempDir
    Path home;
    XrProcess xr;
    Path project;

    @BeforeEach
    void dirs() throws Exception {
        xr = new XrProcess(home);
        project = Files.createDirectories(home.resolve("proj"));
        Files.writeString(project.resolve("A.java"), "class A {}\n");
    }

    XrProcess.Run record(String kind, String report) throws Exception {
        return xr.run(Map.of(), report, "record", "--harness", "cc-subagent", "--model", "claude-opus-5-5", "--thinking", "high", "--kind", kind, "--title", "sub",
                "--project", project.toString(), "--agent", "a123", "-");
    }

    List<Json.Obj> list(String... more) throws Exception {
        var args = new java.util.ArrayList<>(List.of("list", "--json"));
        args.addAll(List.of(more));
        var r = xr.run(args.toArray(String[]::new));
        assertEquals(0, r.exit(), r.err());
        return ((Json.Arr) Json.parse(r.out().strip())).items().stream().map(Json.Obj.class::cast).toList();
    }

    @Test
    void aValidReviewIsADoneSessionWithItsVerdict() throws Exception {
        var r = record("review", REVIEW);
        assertEquals(0, r.exit(), r.err());
        assertTrue(r.out().contains("ended its review: REVISE"), r.out());
        var s = list().getFirst();
        assertEquals("cc-subagent", s.str("harness"));
        assertEquals("claude-opus-5-5", s.str("model"));
        assertEquals("done", s.str("state"));
        assertNull(s.str("attention"));
        assertEquals(XrProcess.ORCHESTRATOR, s.str("orchestrator"));
        var id = s.str("id");
        assertTrue(xr.run("result", id).out().contains("Looked at the change."));
        var calib = xr.run("calib").out();
        assertTrue(calib.contains("cc-subagent") && calib.contains("claude-opus-5-5"), calib);
        assertEquals(0, xr.run("label", id, "--source", "codex:gpt-6.1-sol", "F1=accept:verified").exit());
        assertEquals("a123", Files.readString(xr.state().resolve("runs/" + id + "/agent-id")).strip());
        assertTrue(StateLog.in(xr.state()).readQuietly().skipped().isEmpty());
    }

    @Test
    void aMalformedReportNeedsAttention() throws Exception {
        var r = record("impl", "no envelope here");
        assertEquals(5, r.exit(), r.out() + r.err());
        var s = list().getFirst();
        assertEquals("malformed", s.str("state"));
        assertEquals("failed", s.str("attention"));
        assertEquals("xr result " + s.str("id"), s.str("next"));
        assertEquals(1, list("--attention").size());
        assertEquals(0, list("--orchestrator", "someone-else").size());
        assertEquals(1, list("--orchestrator", XrProcess.ORCHESTRATOR, "--attention").size());
    }

    @Test
    void aQuestionIsAnsweredThroughTheSubagentNotXr() throws Exception {
        assertEquals(10, record("review", QUESTION).exit());
        var s = list().getFirst();
        assertEquals("question", s.str("attention"));
        assertTrue(s.str("next").contains("SendMessage"), s.str("next"));
        var ask = xr.run("ask", s.str("id"), "go on");
        assertEquals(2, ask.exit());
        assertTrue(ask.err().contains("xr cannot run a turn"), ask.err());
        assertEquals(2, xr.run("reply", s.str("id"), "Q1=a").exit());
    }

    @Test
    void aContinuedSubagentsReportIsTheNextTurnOfItsSession() throws Exception {
        assertEquals(5, record("review", "no envelope here").exit());
        assertEquals(1, list("--attention").size());
        var r = record("review", REVIEW);
        assertEquals(0, r.exit(), r.out() + r.err());
        var sessions = list();
        assertEquals(1, sessions.size(), "the continuation is not a second session");
        assertEquals(2, (int) sessions.getFirst().num("turn"));
        assertEquals("done", sessions.getFirst().str("state"));
        assertEquals(0, list("--attention").size(), "the later report supersedes the malformed one");
        var other = xr.run(Map.of(), REVIEW, "record", "--harness", "cc-subagent", "--model", "claude-opus-5-5", "--thinking", "high", "--kind", "review",
                "--project", project.toString(), "--agent", "b456", "-");
        assertEquals(0, other.exit(), other.out() + other.err());
        assertEquals(2, list().size(), "another agent id is another session");
        var otherModel = xr.run(Map.of(), REVIEW, "record", "--harness", "cc-subagent", "--model", "claude-sonnet-5", "--thinking", "high", "--kind", "review",
                "--project", project.toString(), "--agent", "a123", "-");
        assertEquals(0, otherModel.exit(), otherModel.out() + otherModel.err());
        var elsewhere = Files.createDirectories(home.resolve("other"));
        Files.writeString(elsewhere.resolve("A.java"), "class A {}\n");
        var otherProject = xr.run(Map.of(), REVIEW, "record", "--harness", "cc-subagent", "--model", "claude-opus-5-5", "--thinking", "high", "--kind", "review",
                "--project", elsewhere.toString(), "--agent", "a123", "-");
        assertEquals(0, otherProject.exit(), otherProject.out() + otherProject.err());
        assertEquals(4, list().size(), "a report of the same agent with another model or project is a session of its own");
        assertEquals(1, list().stream().filter(s -> s.num("turn") == 2).count(), "only the first session has a second turn");
        assertTrue(StateLog.in(xr.state()).readQuietly().skipped().isEmpty());
    }

    @Test
    void recordRefusesWhatItCannotRecord() throws Exception {
        assertEquals(2, xr.run(Map.of(), REVIEW, "record", "--harness", "codex", "--model", "m", "--thinking", "high", "--kind", "review", "--project", project.toString(), "-").exit());
        assertEquals(2, xr.run(Map.of(), REVIEW, "record", "--harness", "cc-subagent", "--model", "m", "--thinking", "high", "--kind", "chore", "--project", project.toString(), "-").exit());
        assertEquals(2, xr.run(Map.of(), REVIEW, "record", "--harness", "cc-subagent", "--model", "m", "--thinking", "high", "--kind", "plan", "--project", project.toString(), "-").exit());
        var brief = Files.writeString(home.resolve("b.md"), "# b\n");
        var start = xr.run("start", "--model", "cc-subagent:claude-opus-5-5", "--thinking", "high", "--project", project.toString(), brief.toString());
        assertEquals(2, start.exit());
        assertTrue(start.err().contains("recorded with xr record"), start.err());
    }

    @Test
    void aPlanReviewRecordsItsRound() throws Exception {
        var plan = Files.writeString(home.resolve("PLAN.md"), "# plan\n");
        var r = xr.run(Map.of(), REVIEW, "record", "--harness", "cc-subagent", "--model", "claude-opus-5-5", "--thinking", "high", "--kind", "plan",
                "--plan", plan.toString(), "--project", project.toString(), "-");
        assertEquals(3, r.exit(), r.out() + r.err());
        assertTrue(r.out().contains("ended its plan round: REVISE"), r.out());
    }

    @Test
    void envelopeCheckReadsStdin() throws Exception {
        assertEquals(0, xr.run(Map.of(), REVIEW, "envelope-check", "-", "--kind", "review").exit());
        var bad = xr.run(Map.of(), REVIEW, "envelope-check", "-", "--kind", "impl");
        assertEquals(5, bad.exit());
        assertTrue(bad.out().startsWith("MALFORMED"), bad.out());
    }

    @Test
    void tailShowsTheReport() throws Exception {
        record("review", REVIEW);
        var t = xr.run("tail", "--limit", "5");
        assertEquals(0, t.exit(), t.err());
        assertTrue(t.out().lines().anyMatch(l -> l.startsWith("say   Looked at the change.")), t.out());
        assertEquals(2, xr.run("tail", "--limit", "0").exit());
    }

    @Test
    void theTextListIsUnchangedByTheJsonFlags() throws Exception {
        record("review", REVIEW);
        assertEquals(2, xr.run("list", "--attention").exit());
        assertTrue(xr.run("list").out().contains(" review "));
    }
}
