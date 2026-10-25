package xr;

import static xr.Xr.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

final class Reviews {
    static synchronized void append(Map<String, Object> event) throws IOException {
        Files.createDirectories(STATE);
        Files.writeString(REVIEWS, Json.write(event) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /// Every event in reviews.jsonl, in order. A line that is not a JSON object is an error that names the line, since every command reads this file.
    static List<Json.Obj> events() throws IOException {
        var out = new ArrayList<Json.Obj>();
        if (!Files.exists(REVIEWS)) return out;
        var lines = Files.readAllLines(REVIEWS);
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).isBlank()) continue;
            if (!(Json.tryParse(lines.get(i)).orElse(null) instanceof Json.Obj ev)) {
                throw new UserError(REVIEWS + ":" + (i + 1) + " is not a JSON object; fix or remove that line");
            }
            out.add(ev);
        }
        return out;
    }

    static Map<String, Review> all() throws IOException {
        var out = new LinkedHashMap<String, Review>();
        for (var ev : events()) {
            var id = ev.str("id");
            var n = (int) ev.num("turn");
            switch (Optional.ofNullable(ev.str("ev")).orElse("")) {
                case "start" -> {
                    var r = out.get(id);
                    if (r == null) {
                        var kind = ev.str("kind");
                        var harness = ev.str("harness");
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
                    r.turns().add(new Turn(n, ev.str("ts"), null, null, (long) ev.num("pid"), ev.str("pidStart"), ev.str("log"),
                            Optional.ofNullable(ev.str("thinking")).orElse(r.thinking())));
                }
                case "end" -> {
                    var r = out.get(id);
                    if (r == null) continue;
                    r.turns().replaceAll(t -> t.n() == n
                            ? new Turn(n, t.started(), ev.str("ts"), (int) ev.num("exit"), t.pid(), t.pidStart(), t.log(), t.thinking()) : t);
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
