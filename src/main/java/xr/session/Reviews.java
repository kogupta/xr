package xr.session;

import xr.cli.UserError;
import xr.harness.SessionHarness;
import xr.ide.Ide;
import xr.json.Json;
import xr.model.Effort;
import xr.plan.PlanSpec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.*;

import static xr.cli.Env.HOME;

public final class Reviews {
    public static synchronized void append(Map<String, Object> event) throws IOException {
        Files.createDirectories(STATE);
        Files.writeString(REVIEWS, Json.write(event) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /// Every event in reviews.jsonl, in order. A line that is not a JSON object is an error that names the line, since every command reads this file.
    public static List<Json.Obj> events() throws IOException {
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

    public static Map<String, Review> all() throws IOException {
        var out = new LinkedHashMap<String, Review>();
        for (var ev : events()) {
            var id = ev.str("id");
            var n = (int) ev.num("turn");
            switch (Optional.ofNullable(ev.str("ev")).orElse("")) {
                case "start" -> {
                    var r = out.get(id);
                    if (r == null) {
                        r = new Review(id, kindOf(ev), ev.str("model"), Path.of(ev.str("project")), List.of(), ev.str("title"),
                                Path.of(ev.str("runDir")), Optional.empty(), new ArrayList<>());
                    }
                    var dirs = addDirsOf(ev);
                    if (dirs.isPresent()) r = r.withAddDirs(dirs.get());
                    var mode = Optional.ofNullable(ev.str("ide")).map(Ide::parse);
                    if (mode.isPresent() && r.kind() instanceof Kind.Agent a) r = r.withKind(a.withIde(mode.get()));
                    r.turns().add(new Turn(n, Instant.parse(ev.str("ts")), new Turn.State.Running(), (long) ev.num("pid"),
                            Optional.ofNullable(ev.str("pidStart")).map(Instant::parse), Path.of(ev.str("log")),
                            Optional.ofNullable(ev.str("thinking")).flatMap(Effort::of)));
                    out.put(id, r);
                }
                case "end" -> {
                    var r = out.get(id);
                    if (r == null) continue;
                    r.turns().replaceAll(t -> t.n() == n ? t.ended(Instant.parse(ev.str("ts")), (int) ev.num("exit")) : t);
                    if (ev.str("session") != null && r.session().isEmpty()) {
                        out.put(id, r.withSession(ev.str("session")));
                    }
                }
                default -> { }
            }
        }
        return out;
    }

    /// The kind of a session from its turn-1 start event; `ide` there is the mode the session started with.
    static Kind kindOf(Json.Obj ev) {
        var kind = Optional.ofNullable(ev.str("kind")).orElse("review");
        if (kind.equals("chore")) return new Kind.Chore();
        var name = ev.str("harness");
        if (name == null) throw new UserError("the start event of " + ev.str("id") + " in " + REVIEWS + " names no harness");
        var harness = SessionHarness.named(name);
        var ide = Optional.ofNullable(ev.str("ide")).map(Ide::parse).orElse(Ide.AUTO);
        return switch (kind) {
            case "impl" -> new Kind.Impl(harness, ide);
            case "plan" -> new Kind.Plan(harness, ide, planSpecOf(ev));
            default -> new Kind.Review(harness, ide);
        };
    }

    /// The plan options of a plan session, read back from its turn-1 start event.
    static PlanSpec planSpecOf(Json.Obj ev) {
        if (ev.str("plan") == null) throw new UserError("the plan session " + ev.str("id") + " in " + REVIEWS + " names no plan file");
        var loop = !(ev.get("loop") instanceof Json.Bool(boolean value)) || value;
        return new PlanSpec(Path.of(ev.str("plan")), loop, (int) ev.num("maxRounds"));
    }

    /// `addDirs` of a start event: a JSON array, or a comma-separated string in events written before 2026-10-25. Empty when the event has none.
    static Optional<List<Path>> addDirsOf(Json.Obj ev) {
        return switch (ev.get("addDirs")) {
            case Json.Arr(List<Json> items) -> Optional.of(items.stream()
                    .flatMap(i -> i instanceof Json.Str(var p) ? java.util.stream.Stream.of(Path.of(p)) : java.util.stream.Stream.empty()).toList());
            case Json.Str(var s) -> Optional.of(s.isEmpty() ? List.of() : java.util.Arrays.stream(s.split(",")).map(Path::of).toList());
            case null, default -> Optional.empty();
        };
    }

    public static Review find(String id) throws IOException {
        var all = all();
        if (all.isEmpty()) throw new UserError("no reviews yet");
        if (id == null || id.equals("last")) return all.values().stream().reduce((a, b) -> b).orElseThrow();
        var r = all.get(id);
        if (r == null) throw new UserError("no review " + id + "; see `xr list`");
        return r;
    }

    public static final Path STATE = stateHome().resolve("xr");

    public static final Path REVIEWS = STATE.resolve("reviews.jsonl");

    /// `$XDG_STATE_HOME`, or `~/.local/state` when it is unset or empty.
    static Path stateHome() {
        var xdg = System.getenv("XDG_STATE_HOME");
        return xdg == null || xdg.isEmpty() ? HOME.resolve(".local/state") : Path.of(xdg);
    }
}
