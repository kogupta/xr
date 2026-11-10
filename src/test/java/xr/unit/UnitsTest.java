package xr.unit;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/// `systemctl --user show` output captured on the target machine (systemd 255): an active unit, a failed one (exit 3), one killed by SIGKILL, and one that does not exist.
class UnitsTest {
    @Test
    void parsesCapturedShowOutput() throws Exception {
        var text = Files.readString(Path.of(UnitsTest.class.getResource("/fixtures/systemctl/show.txt").toURI()));
        var units = Units.parseShow(text);
        assertEquals(4, units.size());

        var active = units.get("xrcap-active.service");
        assertTrue(active.alive());
        assertEquals("48b8f5d391ec4093a01b740aaae95f5e", active.invocationId());

        var failed = units.get("xrcap-failed.service");
        assertFalse(failed.alive());
        assertTrue(failed.failed());
        assertEquals("exit-code", failed.result());
        assertEquals(3, failed.execMainStatus());

        var killed = units.get("xrcap-killed.service");
        assertEquals("signal", killed.result());
        assertEquals(9, killed.execMainStatus());
        assertFalse(killed.alive());

        var missing = units.get("xrcap-nonexist.service");
        assertEquals("not-found", missing.loadState());
        assertEquals("inactive", missing.activeState());
        assertFalse(missing.alive());
        assertFalse(missing.failed());
    }

    @Test
    void everyStateBesidesInactiveAndFailedIsAlive() {
        for (var state : java.util.List.of("active", "activating", "deactivating", "reloading")) {
            assertTrue(new Units.Status("u", "loaded", state, "", "", 0, 0, 0, "").alive(), state);
        }
        for (var state : java.util.List.of("inactive", "failed")) {
            assertFalse(new Units.Status("u", "loaded", state, "", "", 0, 0, 0, "").alive(), state);
        }
    }
}
