package xr.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.json.Json;
import xr.state.StateLog;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class OwnershipTest {
    @TempDir Path home;

    /// Exit 2 either way; the message says whether ownership let the cancel through to the terminal-turn check.
    private static boolean passesOwnership(XrProcess.Run cancel) {
        assertEquals(2, cancel.exit(), cancel.err());
        return cancel.err().contains("is already");
    }

    private XrProcess.Run cancel(XrProcess xr, Map<String, String> env, String id) throws Exception {
        return xr.run(env, "", "cancel", id);
    }

    @Test
    void ownershipPersistsAcrossProcessesAndTransfersAreFenced() throws Exception {
        var xr = new XrProcess(home);
        var id = Seed.session(xr, Files.createDirectories(home.resolve("project")), Optional.of("parent"), "workflow");
        var list = xr.run("list", "--json", "--owner", "parent");
        var item = (Json.Obj) ((Json.Arr) Json.parse(list.out().strip())).items().getFirst();
        assertEquals(id, item.str("id"));
        assertEquals("workflow", item.str("lineage"));
        assertEquals(1.0, item.num("generation"));
        assertEquals(0, ((Json.Arr) Json.parse(xr.run("list", "--json", "--owner", "fork").out().strip())).items().size());
        String[] args = {"--transfer", "t1", "--owner", "parent", "--generation", "1", "--to", "successor"};
        assertFalse(passesOwnership(cancel(xr, Map.of(), id)));
        assertTrue(passesOwnership(cancel(xr, Map.of("XR_OWNER", "parent", "XR_GENERATION", "1"), id)));
        assertEquals(0, transfer(xr, "prepare", id, args).exit());
        assertEquals(0, transfer(xr, "prepare", id, args).exit());
        assertFalse(passesOwnership(cancel(xr, Map.of("XR_OWNER", "parent", "XR_GENERATION", "1"), id)));
        assertEquals(0, transfer(xr, "finalize", id, args).exit());
        assertEquals(0, transfer(xr, "finalize", id, args).exit());
        assertFalse(passesOwnership(cancel(xr, Map.of("XR_OWNER", "successor", "XR_GENERATION", "2"), id)));
        assertEquals(0, transfer(xr, "release", id, args).exit());
        assertEquals(0, transfer(xr, "release", id, args).exit());
        assertEquals(2, transfer(xr, "prepare", id, args).exit());
        assertFalse(passesOwnership(cancel(xr, Map.of("XR_OWNER", "parent", "XR_GENERATION", "1"), id)));
        assertTrue(passesOwnership(cancel(xr, Map.of("XR_OWNER", "successor", "XR_GENERATION", "2"), id)));
        assertTrue(StateLog.in(xr.state()).readQuietly().skipped().isEmpty());
    }

    @Test
    void abortAndAdoptAreDurableAndGuarded() throws Exception {
        var xr = new XrProcess(home);
        var id = Seed.session(xr, Files.createDirectories(home.resolve("project")), Optional.empty(), "");
        assertEquals(0, xr.run("transfer", "adopt", id, "--transfer", "adopt", "--owner", "unowned", "--generation", "1", "--to", "parent", "--lineage", "line").exit());
        String[] args = {"--transfer", "t2", "--owner", "parent", "--generation", "1", "--to", "next"};
        assertEquals(0, transfer(xr, "prepare", id, args).exit());
        assertEquals(0, transfer(xr, "abort", id, args).exit());
        assertEquals(0, transfer(xr, "abort", id, args).exit());
        assertEquals(2, transfer(xr, "finalize", id, args).exit());
        assertTrue(passesOwnership(cancel(xr, Map.of("XR_OWNER", "parent", "XR_GENERATION", "1"), id)));
    }

    private XrProcess.Run transfer(XrProcess xr, String action, String id, String[] args) throws Exception {
        var all = new ArrayList<>(List.of("transfer", action, id));
        all.addAll(List.of(args));
        return xr.run(all.toArray(String[]::new));
    }
}
