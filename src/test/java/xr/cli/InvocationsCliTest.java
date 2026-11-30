package xr.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.harness.CcSubagent;
import xr.ide.Ide;
import xr.json.Json;
import xr.model.Effort;
import xr.session.Kind;
import xr.state.Event;
import xr.state.ReviewId;
import xr.state.StateLog;
import xr.state.TurnNo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class InvocationsCliTest {
    @TempDir
    Path home;

    List<Json.Obj> lines(XrProcess xr) throws Exception {
        return Files.readAllLines(xr.state().resolve("invocations.jsonl")).stream().map(Json::parse).map(Json.Obj.class::cast).toList();
    }

    List<String> strings(Json.Obj line, String key) {
        return ((Json.Arr) line.get(key)).items().stream().map(v -> ((Json.Str) v).value()).toList();
    }

    @Test
    void successUsageAndInternalErrorsEachWriteOneLine() throws Exception {
        var xr = new XrProcess(home);
        assertEquals(0, xr.run("list").exit());
        assertEquals(2, xr.run("wait", "--bogus", "private-value").exit());
        Files.createDirectories(xr.config());
        Files.createDirectory(xr.config().resolve("profiles.json"));
        var failed = xr.run("profiles");
        assertEquals(70, failed.exit(), failed.err());
        var all = lines(xr);
        assertEquals(3, all.size());
        assertEquals(List.of(0.0, 2.0, 70.0), all.stream().map(l -> l.num("exit")).toList());
        assertEquals(List.of("list", "wait", "profiles"), all.stream().map(l -> l.str("verb")).toList());
        for (var line : all) {
            assertNotNull(Instant.parse(line.str("ts")));
            assertTrue(line.num("ms") >= 0);
            assertEquals(XrProcess.ORCHESTRATOR, line.str("orchestrator"));
            assertNull(line.get("owner"));
            assertNull(line.get("caller"));
            assertEquals(List.of(), strings(line, "targets"));
        }
        assertFalse(Files.exists(xr.state().resolve("reviews.jsonl")));
    }

    @Test
    void valuesPathsAndPositionalTextAreNeverLogged() throws Exception {
        var xr = new XrProcess(home);
        var r = xr.run(Map.of("XR_CALLER", "omp-xr_run", "XR_OWNER", "owner-a", "CLAUDE_CODE_SESSION_ID", ""), "",
                "start", "--model", "secret-model", "--thinking=secret-thinking", "--project", "/private/project", "--detach", "private brief text");
        assertEquals(2, r.exit(), r.err());
        var line = lines(xr).getFirst();
        assertEquals(List.of("model", "thinking", "project", "detach"), strings(line, "flags"));
        assertEquals(1, line.num("positional"));
        assertEquals("omp-xr_run", line.str("caller"));
        assertEquals("owner-a", line.str("owner"));
        assertNull(line.get("orchestrator"));
        var text = Files.readString(xr.state().resolve("invocations.jsonl"));
        for (var secret : List.of("secret-model", "secret-thinking", "/private/project", "private brief text")) assertFalse(text.contains(secret), text);
    }

    @Test
    void unknownVerbsNeverLogTheArgument() throws Exception {
        var xr = new XrProcess(home);
        for (var argument : List.of("/some/path.md", "--project=/p")) {
            var r = xr.run(argument);
            assertEquals(2, r.exit(), r.err());
        }
        var all = lines(xr);
        assertEquals(List.of("unknown", "unknown"), all.stream().map(l -> l.str("verb")).toList());
        var text = Files.readString(xr.state().resolve("invocations.jsonl"));
        for (var part : List.of("/some", "path.md", "--project", "/p")) assertFalse(text.contains(part), text);
    }

    @Test
    void aRecordedSessionLogsTheCreatedIdAndTurn() throws Exception {
        var xr = new XrProcess(home);
        var r = xr.run(Map.of(), "private report text", "record", "--harness", "cc-subagent", "--model", "m", "--thinking", "low",
                "--kind", "impl", "--project", home.toString(), "-");
        assertEquals(5, r.exit(), r.err());
        var review = StateLog.in(xr.state()).readQuietly().reviews().values().iterator().next();
        assertEquals(List.of(review.id() + ":1"), strings(lines(xr).getFirst(), "targets"));
    }

    void start(XrProcess xr, String value, int n) throws Exception {
        var id = ReviewId.of(value);
        var run = Files.createDirectories(xr.state().resolve("runs").resolve(value));
        var kind = new Kind.Impl(new CcSubagent(), Ide.OFF);
        StateLog.in(xr.state()).append(new Event.Start(id, new TurnNo(n), Instant.now(), ProcessHandle.current().pid(),
                ProcessHandle.current().info().startInstant(), run.resolve("turn-" + n + ".jsonl"), Optional.empty(),
                new Event.TurnSettings.Agent(Effort.LOW, Ide.OFF),
                n == 1 ? Optional.of(new Event.Opening(kind, "m", home, "private title", run)) : Optional.empty()));
    }

    void end(XrProcess xr, String value, int n) throws Exception {
        StateLog.in(xr.state()).append(new Event.End(ReviewId.of(value), new TurnNo(n), Instant.now(), 0, Optional.empty()));
    }

    /// Linux's inotify descriptor proves the wait has resolved its targets and opened its WatchService before it is signalled.
    void awaitWatching(Process process) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (process.isAlive() && System.nanoTime() < deadline) {
            try (var descriptors = Files.list(Path.of("/proc", Long.toString(process.pid()), "fd"))) {
                for (var fd : descriptors.toList()) {
                    try {
                        if (Files.readSymbolicLink(fd).toString().contains("inotify")) return;
                    } catch (java.nio.file.NoSuchFileException ignored) {
                        // The process can close a descriptor while /proc is being read.
                    }
                }
            }
            Thread.sleep(10);
        }
        fail("xr wait did not open its WatchService");
    }

    Process wait(XrProcess xr, String... targets) throws Exception {
        var args = new java.util.ArrayList<>(List.of("wait", "--for", "end", "--all", "--timeout", "30s"));
        args.addAll(List.of(targets));
        return xr.builder(Map.of(), args.toArray(String[]::new)).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(home.resolve("wait.err").toFile()).start();
    }

    @Test
    void aWaitRecordsBothTargetsAndItsWholeDuration() throws Exception {
        var xr = new XrProcess(home);
        start(xr, "audit-a", 1);
        start(xr, "audit-b", 1);
        var process = wait(xr, "audit-a:1", "audit-b:1");
        try {
            awaitWatching(process);
            Thread.sleep(250);
            end(xr, "audit-a", 1);
            end(xr, "audit-b", 1);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), Files.readString(home.resolve("wait.err")));
            var all = lines(xr);
            assertEquals(1, all.size());
            assertEquals(List.of("audit-a:1", "audit-b:1"), strings(all.getFirst(), "targets"));
            assertTrue(all.getFirst().num("ms") >= 250, all.toString());
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void aBareIdResolvesToTheLatestTurn() throws Exception {
        var xr = new XrProcess(home);
        start(xr, "audit-a", 1);
        end(xr, "audit-a", 1);
        start(xr, "audit-a", 2);
        end(xr, "audit-a", 2);
        var before = Files.readString(xr.state().resolve("reviews.jsonl"));
        var r = xr.run("wait", "audit-a");
        assertEquals(0, r.exit(), r.err());
        assertEquals(List.of("audit-a:2"), strings(lines(xr).getFirst(), "targets"));
        assertEquals(before, Files.readString(xr.state().resolve("reviews.jsonl")));
    }

    @Test
    void sigtermWritesExactlyOneTerminatedLineForARunningWait() throws Exception {
        var xr = new XrProcess(home);
        start(xr, "audit-a", 1);
        var process = wait(xr, "audit-a");
        try {
            awaitWatching(process);
            process.destroy();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            var all = lines(xr);
            assertEquals(1, all.size());
            assertEquals("terminated", all.getFirst().str("exit"));
            assertEquals(List.of("audit-a:1"), strings(all.getFirst(), "targets"));
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void runTurnIsExcludedEvenWhenItsArgumentsFail() throws Exception {
        var xr = new XrProcess(home);
        assertEquals(2, xr.run("run-turn", "--bogus").exit());
        assertFalse(Files.exists(xr.state().resolve("invocations.jsonl")));
    }

    @Test
    void anUnwritableInvocationLogDoesNotChangeTheExit() throws Exception {
        var xr = new XrProcess(home);
        Files.createDirectories(xr.state().resolve("invocations.jsonl"));
        assertEquals(0, xr.run("help").exit());
        assertEquals(2, xr.run("wait", "--bogus").exit());
    }
}
