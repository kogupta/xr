package xr.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.json.Json;
import xr.state.StateLog;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OwnershipTest {
    @TempDir Path home;

    @Test
    void ownershipPersistsAcrossProcessesAndTransfersAreFenced() throws Exception {
        var xr = new XrProcess(home);
        var project = Files.createDirectory(home.resolve("project"));
        var report = RecordTest.REVIEW;
        var opened = xr.run(Map.of("XR_OWNER", "parent", "XR_LINEAGE", "workflow"), report,
                "record", "--harness", "cc-subagent", "--model", "claude-opus-5-5", "--thinking", "high",
                "--kind", "review", "--project", project.toString(), "-");
        assertEquals(0, opened.exit(), opened.err());
        var list = xr.run("list", "--json", "--owner", "parent");
        var item = (Json.Obj) ((Json.Arr) Json.parse(list.out().strip())).items().getFirst();
        var id = item.str("id");
        assertEquals("workflow", item.str("lineage"));
        assertEquals(1.0, item.num("generation"));
        assertEquals(0, ((Json.Arr) Json.parse(xr.run("list", "--json", "--owner", "fork").out().strip())).items().size());
        String[] args = {"--transfer", "t1", "--owner", "parent", "--generation", "1", "--to", "successor"};
        assertEquals(2, xr.run("label", id, "--source", "codex:other", "F1=accept:verified").exit());
        assertEquals(0, transfer(xr, "prepare", id, args).exit());
        assertEquals(0, transfer(xr, "prepare", id, args).exit());
        assertEquals(2, xr.run(Map.of("XR_OWNER", "parent", "XR_GENERATION", "1"), "", "label", id, "--source", "codex:other", "F1=accept:verified").exit());
        assertEquals(0, transfer(xr, "finalize", id, args).exit());
        assertEquals(0, transfer(xr, "finalize", id, args).exit());
        assertEquals(2, xr.run(Map.of("XR_OWNER", "successor", "XR_GENERATION", "2"), "", "label", id, "--source", "codex:other", "F1=accept:verified").exit());
        assertEquals(0, transfer(xr, "release", id, args).exit());
        assertEquals(0, transfer(xr, "release", id, args).exit());
        assertEquals(2, transfer(xr, "prepare", id, args).exit());
        assertEquals(2, xr.run(Map.of("XR_OWNER", "parent", "XR_GENERATION", "1"), "", "label", id, "--source", "codex:other", "F1=accept:verified").exit());
        assertEquals(0, xr.run(Map.of("XR_OWNER", "successor", "XR_GENERATION", "2"), "", "label", id, "--source", "codex:other", "F1=accept:verified").exit());
        assertTrue(StateLog.in(xr.state()).readQuietly().skipped().isEmpty());
    }

    @Test
    void abortAndAdoptAreDurableAndGuarded() throws Exception {
        var xr = new XrProcess(home);
        var project = Files.createDirectory(home.resolve("project"));
        assertEquals(0, xr.run(Map.of(), RecordTest.REVIEW, "record", "--harness", "cc-subagent", "--model", "claude-opus-5-5",
                "--thinking", "high", "--kind", "review", "--project", project.toString(), "-").exit());
        var item = (Json.Obj) ((Json.Arr) Json.parse(xr.run("list", "--json").out().strip())).items().getFirst();
        var id = item.str("id");
        assertEquals(0, xr.run("transfer", "adopt", id, "--transfer", "adopt", "--owner", "unowned", "--generation", "1", "--to", "parent", "--lineage", "line").exit());
        String[] args = {"--transfer", "t2", "--owner", "parent", "--generation", "1", "--to", "next"};
        assertEquals(0, transfer(xr, "prepare", id, args).exit());
        assertEquals(0, transfer(xr, "abort", id, args).exit());
        assertEquals(0, transfer(xr, "abort", id, args).exit());
        assertEquals(2, transfer(xr, "finalize", id, args).exit());
        assertEquals(0, xr.run(Map.of("XR_OWNER", "parent", "XR_GENERATION", "1"), "", "label", id, "--source", "codex:other", "F1=accept:verified").exit());
    }

    @Test
    void racingMutationAndPrepareAreSerializedAcrossJvms() throws Exception {
        var xr = new XrProcess(home);
        var project = Files.createDirectory(home.resolve("project"));
        assertEquals(0, xr.run(Map.of("XR_OWNER", "parent"), RecordTest.REVIEW, "record", "--harness", "cc-subagent",
                "--model", "claude-opus-5-5", "--thinking", "high", "--kind", "review", "--project", project.toString(), "-").exit());
        var item = (Json.Obj) ((Json.Arr) Json.parse(xr.run("list", "--json").out().strip())).items().getFirst();
        var id = item.str("id");
        String[] args = {"--transfer", "race", "--owner", "parent", "--generation", "1", "--to", "next"};
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var gate = new java.util.concurrent.CountDownLatch(1);
            var label = pool.submit(() -> {
                gate.await();
                return xr.run(Map.of("XR_OWNER", "parent", "XR_GENERATION", "1"), "", "label", id, "--source", "codex:other", "F1=accept:verified");
            });
            var prepare = pool.submit(() -> {
                gate.await();
                return transfer(xr, "prepare", id, args);
            });
            gate.countDown();
            var l = label.get();
            assertEquals(0, prepare.get().exit());
            assertTrue(l.exit() == 0 || l.exit() == 2);
            var events = StateLog.in(xr.state()).readQuietly().events();
            var fence = java.util.stream.IntStream.range(0, events.size())
                    .filter(i -> events.get(i) instanceof xr.state.Event.Ownership o && o.action().equals("prepare")).findFirst().orElseThrow();
            for (int i = fence + 1; i < events.size(); i++) assertFalse(events.get(i) instanceof xr.state.Event.Label);
        }
    }

    private XrProcess.Run transfer(XrProcess xr, String action, String id, String[] args) throws Exception {
        var all = new java.util.ArrayList<>(java.util.List.of("transfer", action, id));
        all.addAll(java.util.List.of(args));
        return xr.run(all.toArray(String[]::new));
    }
}
