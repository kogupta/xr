package xr;

import static xr.Xr.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

final class Reviews {
    static synchronized void append(Map<String, Object> event) throws IOException {
        Files.createDirectories(STATE);
        Files.writeString(REVIEWS, Json.write(event) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    static Map<String, Review> all() throws IOException {
        var out = new LinkedHashMap<String, Review>();
        if (!Files.exists(REVIEWS)) return out;
        for (var line : Files.readAllLines(REVIEWS)) {
            if (line.isBlank() || !(Json.parse(line) instanceof Json.Obj ev)) continue;
            var id = ev.str("id");
            var n = (int) ev.num("turn");
            switch (ev.str("ev")) {
                case "start" -> {
                    var r = out.get(id);
                    if (r == null) {
                        // Runs logged before `kind` existed are reviews; before `harness`, chores ran in agy and the rest in omp.
                        var kind = Optional.ofNullable(ev.str("kind")).orElse("review");
                        var harness = Optional.ofNullable(ev.str("harness")).orElse(kind.equals("chore") ? "agy" : "omp");
                        r = new Review(id, kind, harness, ev.str("model"), ev.str("thinking"),
                                ev.str("project"), Optional.ofNullable(ev.str("addDirs")).orElse(""),
                                Optional.ofNullable(ev.str("ide")).map(Ide::parse).orElse(Ide.AUTO),
                                ev.str("title"), ev.str("runDir"), null, new ArrayList<>(), planSpecOf(ev));
                        out.put(id, r);
                    }
                    if (ev.str("addDirs") != null && !ev.str("addDirs").equals(r.addDirs())) {
                        r = r.withAddDirs(ev.str("addDirs"));
                        out.put(id, r);
                    }
                    var mode = Optional.ofNullable(ev.str("ide")).map(Ide::parse);
                    if (mode.isPresent() && mode.get() != r.ide()) {
                        r = r.withIde(mode.get());
                        out.put(id, r);
                    }
                    r.turns().add(new Turn(n, ev.str("ts"), null, null, (long) ev.num("pid"), ev.str("log"),
                            Optional.ofNullable(ev.str("thinking")).orElse(r.thinking())));
                }
                case "end" -> {
                    var r = out.get(id);
                    if (r == null) continue;
                    r.turns().replaceAll(t -> t.n() == n
                            ? new Turn(n, t.started(), ev.str("ts"), (int) ev.num("exit"), t.pid(), t.log(), t.thinking()) : t);
                    if (ev.str("session") != null && r.session() == null) {
                        out.put(id, r.withSession(ev.str("session")));
                    }
                }
                default -> { }
            }
        }
        return out;
    }

    static Review find(String id) throws IOException {
        var all = all();
        if (all.isEmpty()) throw new UserError("no reviews yet");
        if (id == null || id.equals("last")) return all.values().stream().reduce((a, b) -> b).orElseThrow();
        var r = all.get(id);
        if (r == null) throw new UserError("no review " + id + "; see `xr list`");
        return r;
    }
}
