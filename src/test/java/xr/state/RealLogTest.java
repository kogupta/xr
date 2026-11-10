package xr.state;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.json.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// Reads a copy of the real event log, `${XDG_STATE_HOME:-~/.local/state}/xr/reviews.jsonl`, so every shape xr has written still parses. The real file is only copied, never opened for writing; the test is skipped where it does not exist.
class RealLogTest {
    @Test
    void everyLineOfTheRealLogParsesAndRoundTrips(@TempDir Path dir) throws IOException {
        var xdg = System.getenv("XDG_STATE_HOME");
        var real = (xdg == null || xdg.isEmpty() ? Path.of(System.getProperty("user.home"), ".local/state") : Path.of(xdg)).resolve("xr/reviews.jsonl");
        assumeTrue(Files.isRegularFile(real), "no event log at " + real);
        var copy = Files.copy(real, dir.resolve("reviews.jsonl"));
        var lines = Files.readAllLines(copy);

        var history = new StateLog(copy).read();
        assertEquals(java.util.List.of(), history.skipped(), "every line of the real log reads");

        // as many events of each kind as the raw lines have
        var raw = new HashMap<String, Integer>();
        lines.stream().filter(l -> !l.isBlank()).forEach(l -> {
            var o = (Json.Obj) Json.parse(l);
            if ("batch".equals(o.str("ev"))) ((Json.Arr) o.get("events")).items().forEach(e -> raw.merge(((Json.Obj) e).str("ev"), 1, Integer::sum));
            else raw.merge(o.str("ev"), 1, Integer::sum);
        });
        var typed = new HashMap<String, Integer>();
        history.events().forEach(e -> typed.merge(EventCodec.toJson(e).get("ev").toString(), 1, Integer::sum));
        assertEquals(raw, typed);

        // each turn-1 start (a legacy session) or turn-1 launch (a unit or a recorded subagent) opens one session
        var opened = history.events().stream().filter(e -> e instanceof Event.Start s && s.turn().isFirst() || e instanceof Event.Launch l && l.turn().isFirst()).count();
        assertEquals(opened, history.reviews().size());

        // rendering is a fixed point after one normalising pass (old addDirs strings become arrays, dropped fields go)
        for (var e : history.events()) assertEquals(e, EventCodec.parse(EventCodec.render(e)));

        // verdict lines render back to the same text: `xr result --json` prints them unchanged
        for (var l : lines) {
            if (l.startsWith("{\"ev\":\"verdict\"")) assertEquals(Json.render(Json.parse(l)), EventCodec.render(EventCodec.parse(l)));
        }
    }
}
