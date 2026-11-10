package xr.session;

import xr.harness.HarnessName;
import xr.state.History;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/// How many turns may run at once per harness. Capacity lives in one file, `${XDG_CONFIG_HOME:-~/.config}/xr/slots.properties` (`omp=1`, `codex=2`), read inside each launch transaction so every xr process uses the same numbers; a harness it does not name gets 1. agy stays at 1 whatever the file says (its terms ask for human-paced use). A slot is held from a turn's `launch` to its terminal event; occupancy derives from the log, and from the pid of a legacy turn.
public final class Slots {
    private Slots() {}

    public static final String FILE = "slots.properties";

    public static int capacity(Path configDir, HarnessName harness) throws IOException {
        if (harness == HarnessName.AGY) return 1;
        var file = configDir.resolve(FILE);
        if (!Files.isRegularFile(file)) return 1;
        var p = new Properties();
        try (Reader in = Files.newBufferedReader(file)) {
            p.load(in);
        }
        var value = p.getProperty(harness.key());
        if (value == null) return 1;
        try {
            return Math.max(1, Integer.parseInt(value.strip()));
        } catch (NumberFormatException e) {
            throw new xr.cli.UserError(file + ": " + harness.key() + "=" + value + " is not a number of slots");
        }
    }

    /// The open turns of a harness, as `<id>:<turn>`.
    public static List<String> holders(History h, HarnessName harness) {
        var out = new ArrayList<String>();
        for (var r : h.reviews().values()) {
            if (r.harness().id() != harness) continue;
            for (var t : r.turns()) {
                if (t.open()) out.add(r.id() + ":" + t.n());
            }
        }
        return out;
    }
}
