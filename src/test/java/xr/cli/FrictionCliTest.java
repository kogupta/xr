package xr.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.friction.FrictionKind;
import xr.friction.FrictionLog;
import xr.json.Json;
import xr.state.StateLog;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// `xr friction add|resolve`, `xr health`, and the friction of commands that exit 2, each in its own JVM against a temporary state directory.
class FrictionCliTest {
    @TempDir
    Path home;

    FrictionLog log(XrProcess xr) {
        return FrictionLog.of(StateLog.in(xr.state()));
    }

    @Test
    void aUsageErrorOfAnyCommandIsRecordedAndTheExitStays2() throws Exception {
        var xr = new XrProcess(home);
        var r = xr.run("wait", "--bogus", "x");
        assertEquals(2, r.exit(), r.err());
        assertEquals(2, xr.run("nonsense").exit());
        assertEquals(2, xr.run("start", "--model", "codex:gpt-6.1-sol", "--thinking", "high").exit());
        var all = log(xr).read().occurrences();
        assertEquals(3, all.size(), all.toString());
        assertTrue(all.stream().allMatch(o -> o.kind() == FrictionKind.USAGE_ERROR && o.orchestrator().equals(Optional.of(XrProcess.ORCHESTRATOR))));
        assertTrue(all.getFirst().detail().startsWith("wait: unknown flag --bogus"), all.getFirst().detail());
        assertEquals("nonsense: unknown command", all.get(1).detail());
        assertEquals(Optional.of("codex"), all.get(2).harness());
        assertEquals(Optional.of("gpt-6.1-sol"), all.get(2).model());
        assertFalse(Files.exists(xr.state().resolve("reviews.jsonl")), "friction never writes the event log");
    }

    @Test
    void bareXrPrintsUsageExits2AndRecordsNoFriction() throws Exception {
        var xr = new XrProcess(home);
        var r = xr.run();
        assertEquals(2, r.exit(), r.err());
        assertTrue((r.out() + r.err()).contains("usage:"), r.out() + r.err());
        assertTrue(log(xr).read().occurrences().isEmpty());
    }

    @Test
    void aMalformedRecordedReportAndTheFailuresOfCommandsAboutItCarryTheSession() throws Exception {
        var xr = new XrProcess(home);
        var project = Files.createDirectories(home.resolve("proj"));
        var r = xr.run(Map.of(), "no envelope here", "record", "--harness", "cc-subagent", "--model", "claude-opus-5-5", "--thinking", "high", "--kind", "impl",
                "--project", project.toString(), "-");
        assertEquals(5, r.exit(), r.err());
        var id = xr.state().resolve("runs").toFile().list()[0];
        assertEquals(2, xr.run("wait", "--for", "bogus", "--json", id + ":2").exit());
        assertEquals(2, xr.run("recover", "--resume", "last").exit());
        var all = log(xr).read().occurrences();
        assertEquals(List.of(FrictionKind.MALFORMED_ENVELOPE, FrictionKind.USAGE_ERROR, FrictionKind.USAGE_ERROR), all.stream().map(o -> o.kind()).toList(), all.toString());
        for (var o : all) {
            assertEquals(Optional.of(id), o.session().map(s -> s.value()), o.toString());
            assertEquals(Optional.of("cc-subagent"), o.harness());
            assertEquals(Optional.of("claude-opus-5-5"), o.model());
        }
        assertEquals(Optional.of(new xr.state.TurnNo(1)), all.get(0).turn());
        assertTrue(all.get(0).detail().startsWith("an impl envelope is malformed: "), all.get(0).detail());
        assertEquals(Optional.of(new xr.state.TurnNo(2)), all.get(1).turn(), "the turn the command named");
        assertEquals(Optional.empty(), all.get(2).turn());
    }

    @Test
    void aStateDirectoryThatCannotBeWrittenLeavesTheCommandAlone() throws Exception {
        var xr = new XrProcess(home);
        Files.writeString(home.resolve("state"), "a file where the state directory should be");
        var r = xr.run("wait", "--bogus", "x");
        assertEquals(2, r.exit(), r.err());
        assertTrue(r.err().contains("unknown flag --bogus"), r.err());
        assertFalse(r.err().contains("internal error"), r.err());
    }

    @Test
    void addResolveAndHealth() throws Exception {
        var xr = new XrProcess(home);
        var added = xr.run("friction", "add", "--kind", "guard-denial", "--detail", "peer-guard: ask the user for model and effort first");
        assertEquals(0, added.exit(), added.err());
        var fingerprint = added.out().strip().substring("recorded ".length());
        assertTrue(fingerprint.startsWith("guard-denial-"), added.out());
        for (int i = 0; i < 2; i++) assertEquals(0, xr.run("friction", "add", "--kind", "guard-denial", "--detail", "peer-guard: ask the user for model and effort first").exit());
        assertEquals(2, xr.run("friction", "add", "--kind", "usage-error", "--detail", "x").exit(), "xr records its own kinds itself");

        var health = xr.run("health", "--json");
        assertEquals(0, health.exit(), health.err());
        var json = (Json.Obj) Json.parse(health.out());
        var alert = ((Json.Arr) json.get("alert")).items();
        assertEquals(List.of(new Json.Str(fingerprint)), alert, health.out());
        assertTrue(xr.run("health").out().contains(fingerprint));

        assertEquals(2, xr.run("friction", "resolve", "guard-denial-00000000", "--commit", "abc1234").exit(), "an unknown fingerprint");
        assertEquals(2, xr.run("friction", "resolve", fingerprint, "--commit", "not-a-sha").exit());
        assertEquals(0, xr.run("friction", "resolve", fingerprint, "--commit", "abc1234").exit());
        var after = (Json.Obj) Json.parse(xr.run("health", "--json").out());
        assertEquals(List.of(), ((Json.Arr) after.get("alert")).items());
        assertEquals(1.0, after.num("hiddenResolved"));
    }

    @Test
    void ownerNamesTheOrchestratorWhenClaudeSessionIsBlank() throws Exception {
        var xr = new XrProcess(home);
        var added = xr.run(Map.of("CLAUDE_CODE_SESSION_ID", "", "XR_OWNER", "omp-1"), "", "friction", "add", "--kind", "cli-usage", "--detail", "x");
        assertEquals(0, added.exit(), added.err());
        assertEquals(Optional.of("omp-1"), log(xr).read().occurrences().getFirst().orchestrator());
    }

    @Test
    void aCliUsageRightAfterXrsOwnUsageErrorIsTheSameFailure() throws Exception {
        var xr = new XrProcess(home);
        assertEquals(2, xr.run("wait", "--bogus", "x").exit());
        var covered = xr.run("friction", "add", "--kind", "cli-usage", "--detail", "xr wait --bogus x exited 2");
        assertEquals(0, covered.exit(), covered.err());
        assertTrue(covered.out().startsWith("covered "), covered.out());
        var other = xr.run(Map.of("CLAUDE_CODE_SESSION_ID", "another"), "", "friction", "add", "--kind", "cli-usage", "--detail", "xr: command not found");
        assertTrue(other.out().startsWith("recorded "), other.out());
        assertEquals(List.of(FrictionKind.USAGE_ERROR, FrictionKind.CLI_USAGE), log(xr).read().occurrences().stream().map(o -> o.kind()).toList());
    }
}
