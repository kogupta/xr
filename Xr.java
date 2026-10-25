package xr;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/// xr: drive a single reviewer or implementation session (omp, codex or claude) from one-shot shell calls.
///
/// Every launch requires an explicit, validated model and thinking level; nothing defaults. State is an append-only event log (${XDG_STATE_HOME:-~/.local/state}/xr/reviews.jsonl) plus one omp JSON event log per turn.
public final class Xr {

    static final Path HOME = Path.of(System.getProperty("user.home"));
    static final Path STATE = stateHome().resolve("xr");
    static final Path REVIEWS = STATE.resolve("reviews.jsonl");
    static final String DEFAULT_MAX_TIME = "45m";
    static final String DEFAULT_IMPL_MAX_TIME = "90m";
    static final String DEFAULT_CHORE_MAX_TIME = "30m";
    /// The agy model for chores unless `--model` says otherwise (owner's choice, 2026-10-02).
    static final String DEFAULT_CHORE_MODEL = "gemini-3.8-flash-medium";
    static final Duration ACCEPTANCE_TIMEOUT = Duration.ofMinutes(10);
    static final List<String> COMMANDS = List.of("models", "preflight", "facade", "start", "impl", "chore", "agy-models",
            "ask", "status", "result", "list", "plan", "verdict-check");

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            usage();
            System.exit(2);
        }
        var rest = List.of(args).subList(1, args.length);
        try {
            if (COMMANDS.contains(args[0])) migrateLegacyState();
            switch (args[0]) {
                case "models" -> models(Flags.parse(rest));
                case "preflight" -> preflight(Flags.parse(rest));
                case "facade" -> System.exit(facade(Flags.parse(rest)));
                case "start" -> System.exit(start(Flags.parse(rest), "review"));
                case "impl" -> System.exit(start(Flags.parse(rest), "impl"));
                case "plan" -> System.exit(start(Flags.parse(rest), "plan"));
                case "chore" -> System.exit(chore(Flags.parse(rest)));
                case "agy-models" -> AgyModels.load().forEach(System.out::println);
                case "ask" -> System.exit(ask(Flags.parse(rest)));
                case "status" -> status(Flags.parse(rest));
                case "result" -> result(Flags.parse(rest));
                case "list" -> list();
                case "verdict-check" -> System.exit(verdictCheck(Flags.parse(rest)));
                default -> {
                    usage();
                    System.exit(2);
                }
            }
        } catch (UserError e) {
            System.err.println("xr: " + e.getMessage());
            System.exit(2);
        }
    }

    static void usage() {
        System.err.println("""
                usage:
                  xr models [--harness omp|codex|claude]     model list with thinking levels (omp: live; codex: ~/.codex cache; claude: fixed)
                  xr start --model [omp:<provider/id> | codex:<id> | claude:<alias>] --thinking <level> --project <abs dir>
                           [--title <t>] [--add-dir <abs dir>[,<abs dir>...]] [--max-time 45m] <brief.md | ->
                           [--ide auto|require|off]  auto (default): IDE tools when the project's .mcp.json has an
                                                     idea-facade4j entry and IntelliJ is ready, else a warning;
                                                     require: fail when IntelliJ is not ready; off: no IDE tools.
                                                     codex has no IDE tools: auto and off run without them, require is an error
                  xr impl  (same flags as start; --max-time defaults to 90m)
                           an implementation session: may edit the project, never commits; a claude impl brief needs
                           a "## Build" section with the build and test command
                  xr plan --model [omp:<provider/id> | codex:<id> | claude:<alias>] --thinking <level> --project <abs dir>
                           --plan <abs path of the plan file> [--no-loop] [--max-rounds 5] [--title <t>] [--add-dir <abs dir>[,...]]
                           [--max-time 45m] [--ide auto|require|off] <brief.md | ->
                           a read-only reviewer of the plan file. Each turn ends with a verdict: AGREE, REVISE or BLOCKED.
                           Exit: 0 AGREE, 3 REVISE, 4 BLOCKED, 5 malformed verdict, 6 REVISE at the round limit, 1 run failed.
                           Loop (default): after a REVISE, `xr ask <id> @file` where "## Dispositions" has one line per open
                           finding: `F1: accepted|rejected|superseded - <reason>`
                  xr verdict-check <file>                    the verdict of a saved final answer (exit 0, 3, 4 or 5)
                  xr chore [--model [agy:]<agy model>] --project <abs git dir> [--title <t>] [--max-time 30m] <brief.md | ->
                           a mechanical chore in agy (default model gemini-3.8-flash-medium, no IDE tools); the brief
                           needs a "## Files" list (paths/globs) and a "## Acceptance" ```sh block. After every turn xr
                           checks: HEAD and branch unchanged, only listed files changed, acceptance exits 0 (exit 1 if not)
                  xr agy-models                              live agy model list
                  xr preflight --project <abs dir>             check IntelliJ + facade without launching a model
                  xr ask [<id>] <message | @file> [--thinking <level>] [--add-dir <abs>,...] [--max-time 45m|90m] [--ide auto|require|off]
                                             (--thinking changes effort for this and later turns; same model;
                                              a review stays a review, an impl session stays an impl session, a plan stays a plan)
                  xr status [<review-id>]
                  xr result [<review-id>] [--turn N]
                  xr list
                  XR_NO_IDE=1 xr start|impl|ask ...          same as --ide off (docs-only work, no IDE tools)
                  xr facade [--project <abs dir>] <tool> [<json args>]   one IdeaFacade4J call (find, symbol, diagnostics, test, ...)
                review-id defaults to the most recent review.""");
    }

    // ---------------------------------------------------------------- commands

    static void models(Flags f) throws IOException, InterruptedException {
        var name = f.get("harness").orElse("omp");
        var catalog = Harness.named(name).catalog();
        if (catalog.models().isEmpty()) {
            throw new UserError("`" + name + " models` returned no models; run `" + name + " login` first");
        }
        catalog.models().forEach(m -> System.out.println(m.id() + "  thinking: " + String.join(",", m.thinking())));
    }

    /// `kind` is "review" (read-only by instruction, nudge.md), "impl" (may edit, never commits, nudge-impl.md) or "plan" (read-only, ends with a verdict; see [#planRound]).
    static int start(Flags f, String kind) throws IOException, InterruptedException {
        var asked = ModelArg.parse(f.required("model", "pick one from `xr models`"));
        var harness = Harness.named(asked.harness().orElse("omp"));
        if (harness instanceof Agy) throw new UserError("start runs omp, codex or claude; a chore runs in agy (xr chore)");
        var model = asked.model();
        var thinking = f.required("thinking", "pick a level listed for the model in `xr models`");
        var project = Path.of(f.required("project", "absolute path of the repo to work in"));
        if (!project.isAbsolute() || !Files.isDirectory(project)) {
            throw new UserError("--project must be an existing absolute directory: " + project);
        }
        if (f.positional().size() != 1) {
            throw new UserError("start takes exactly one brief file (or - for stdin)");
        }
        var plan = kind.equals("plan") ? PlanSpec.parse(f) : null;
        var addDirs = f.get("add-dir").map(v -> List.of(v.split(","))).orElse(List.of());
        for (var d : addDirs) {
            if (!Path.of(d).isAbsolute() || !Files.isDirectory(Path.of(d))) {
                throw new UserError("--add-dir must be existing absolute directories: " + d);
            }
        }
        if (harness instanceof Omp) checkOmpFlags();
        var resolved = harness.catalog().resolve(model, thinking);
        var mode = requestedIde(f, Ide.AUTO);
        var ide = ideFor(harness, mode, project);
        var brief = readArg(f.positional().getFirst(), true);
        if (harness instanceof Claude && kind.equals("impl")) Claude.build(brief); // refuses before any model turn

        var id = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        var runDir = STATE.resolve("runs").resolve(id);
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("brief.md"), brief);
        writeRunConfig(runDir, project, kind, ide);

        var review = new Review(id, kind, harness.name(), resolved.id(), thinking, project.toString(), String.join(",", addDirs), mode,
                f.get("title").orElse(firstLine(brief)), runDir.toString(), null, new ArrayList<>(), plan);
        var message = plan == null ? brief : "Plan file: " + plan.path() + "\n\n" + brief;
        return runTurn(review, 1, message, thinking, f.get("max-time").orElse(review.defaultMaxTime()), ide);
    }

    /// A chore runs in agy: no IDE, no thinking flag (the agy model id carries its effort), and xr checks the result itself after every turn (see [Chore#verify]).
    static int chore(Flags f) throws IOException, InterruptedException {
        var model = f.get("model").map(m -> ModelArg.parse(m).forHarness("agy")).orElse(DEFAULT_CHORE_MODEL);
        var project = Path.of(f.required("project", "absolute path of the git repo to work in"));
        if (!project.isAbsolute() || !Files.isDirectory(project)) {
            throw new UserError("--project must be an existing absolute directory: " + project);
        }
        if (f.positional().size() != 1) {
            throw new UserError("chore takes exactly one brief file (or - for stdin)");
        }
        if (!AgyModels.load().contains(model)) {
            throw new UserError("unknown agy model '" + model + "'; valid:\n  " + String.join("\n  ", AgyModels.load()));
        }
        var brief = readArg(f.positional().getFirst(), true);
        Chore.parse(brief); // refuses a brief without Files and Acceptance before any model turn

        var id = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        var runDir = STATE.resolve("runs").resolve(id);
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("brief.md"), brief);
        Chore.Baseline.capture(project).save(runDir);
        writeRunConfig(runDir, project, "chore", false);

        var review = new Review(id, "chore", "agy", model, "-", project.toString(), "", Ide.OFF,
                f.get("title").orElse(firstLine(brief)), runDir.toString(), null, new ArrayList<>());
        return runTurn(review, 1, brief, "-", f.get("max-time").orElse(review.defaultMaxTime()), false);
    }

    static void preflight(Flags f) throws IOException, InterruptedException {
        IntelliJ.preflight(Path.of(f.required("project", "absolute path of the IntelliJ project or module")));
        System.out.println("ok");
    }

    /// One IdeaFacade4J tool call over stdio: handshake, tools/call, print the text result. Exit 1 if the tool reports an error. `--project` fills the call's `project_path` when the json args leave it out.
    static int facade(Flags f) throws IOException, InterruptedException {
        var pos = f.positional();
        if (pos.isEmpty()) {
            throw new UserError("usage: xr facade [--project <dir>] <tool> [<json args>]   (tools: xr facade tools)");
        }
        var project = f.get("project");
        var pb = new ProcessBuilder(IntelliJ.FACADE.toString()).redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.environment().put("IDEA_FACADE_INDEX_URL", IntelliJ.INDEX_URL);
        pb.environment().put("IDEA_FACADE_NATIVE_URL", IntelliJ.NATIVE_URL);
        var proc = pb.start();
        try (var in = proc.inputReader(StandardCharsets.UTF_8); var out = proc.outputWriter(StandardCharsets.UTF_8)) {
            out.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"xr\",\"version\":\"1\"}}}\n");
            out.write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n");
            var listOnly = pos.getFirst().equals("tools");
            if (listOnly) {
                out.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}\n");
            } else {
                var args = pos.size() > 1 ? pos.get(1) : "{}";
                if (!(Json.parse(args) instanceof Json.Obj parsed)) throw new UserError("json args must be an object");
                if (project.isPresent() && !parsed.fields().containsKey("project_path")) {
                    var rest = args.strip().substring(1).strip();
                    args = "{\"project_path\":" + Json.quote(project.get()) + (rest.equals("}") ? "}" : "," + rest);
                }
                out.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":" + Json.quote(pos.getFirst())
                        + ",\"arguments\":" + args + "}}\n");
            }
            out.flush();
            String line;
            while ((line = in.readLine()) != null) {
                if (!(Json.parse(line) instanceof Json.Obj m) || m.num("id") != 2) continue;
                if (m.get("error") instanceof Json.Obj e) {
                    System.out.println("error: " + e.str("message"));
                    return 1;
                }
                var r = (Json.Obj) m.get("result");
                if (listOnly) {
                    ((Json.Arr) r.get("tools")).items().forEach(t -> {
                        var to = (Json.Obj) t;
                        var props = to.get("inputSchema") instanceof Json.Obj sch && sch.get("properties") instanceof Json.Obj pr
                                ? String.join(",", pr.fields().keySet()) : "";
                        System.out.println(to.str("name") + "  (" + props + ")");
                    });
                    return 0;
                }
                if (r.get("content") instanceof Json.Arr parts) {
                    parts.items().forEach(p -> System.out.println(((Json.Obj) p).str("text")));
                }
                return r.get("isError") instanceof Json.Bool(var b) && b ? 1 : 0;
            }
            System.out.println("error: facade exited without a reply (run xr preflight --project " + project.orElse("<dir>") + ")");
            return 1;
        } finally {
            proc.destroy();
        }
    }

    static int ask(Flags f) throws IOException, InterruptedException {
        var pos = f.positional();
        if (pos.isEmpty() || pos.size() > 2) {
            throw new UserError("ask takes [<review-id>] <message | @file>");
        }
        var review = Reviews.find(pos.size() == 2 ? pos.getFirst() : null);
        if (review.session() == null) {
            throw new UserError("review " + review.id() + " has no session id yet (first turn still running or failed)");
        }
        if (review.running()) {
            throw new UserError("review " + review.id() + " is still running; wait for it to finish");
        }
        var message = readArg(pos.getLast(), false);
        var dispositions = List.<Disposition>of();
        if (review.plan() != null) {
            dispositions = planDispositions(review, message);
            message = "Plan file (read it again, the planner may have changed it): " + review.plan().path() + "\n\n" + message;
        }
        if (f.get("add-dir").isPresent()) {
            var dirs = new java.util.LinkedHashSet<>(review.addDirs().isEmpty() ? List.<String>of() : List.of(review.addDirs().split(",")));
            for (var d : f.get("add-dir").get().split(",")) {
                if (!Path.of(d).isAbsolute() || !Files.isDirectory(Path.of(d))) {
                    throw new UserError("--add-dir must be existing absolute directories: " + d);
                }
                dirs.add(d);
            }
            review = review.withAddDirs(String.join(",", dirs));
        }
        var thinking = review.turns().getLast().thinking();
        if (f.get("thinking").isPresent() && review.kind().equals("chore")) {
            throw new UserError("a chore has no --thinking: the agy model id carries its effort; start a new chore with another --model");
        }
        if (f.get("thinking").isPresent()) {
            if (review.harness() instanceof Omp) checkOmpFlags();
            thinking = review.harness().catalog().resolve(review.model(), f.get("thinking").get()).thinking().stream()
                    .filter(f.get("thinking").get()::equals).findFirst().orElseThrow();
        }
        if (f.get("ide").isPresent() && review.kind().equals("chore")) {
            throw new UserError("a chore has no --ide: it runs in agy without IDE tools");
        }
        review = review.withIde(requestedIde(f, review.ide()));
        var ide = !review.kind().equals("chore") && ideFor(review.harness(), review.ide(), Path.of(review.project()));
        return runTurn(review, review.turns().size() + 1, message, thinking, f.get("max-time").orElse(review.defaultMaxTime()), ide, dispositions);
    }

    static void status(Flags f) throws IOException {
        var review = Reviews.find(f.positional().isEmpty() ? null : f.positional().getFirst());
        var turn = review.turns().getLast();
        var log = Path.of(turn.log());
        var events = EventLog.read(log);
        var elapsed = Duration.between(Instant.parse(turn.started()),
                turn.ended() == null ? Instant.now() : Instant.parse(turn.ended()));
        System.out.printf("%-8s %s  %s%n", review.kind(), review.id(), review.title());
        System.out.printf("model    %s  thinking=%s%n", review.model(), turn.thinking());
        System.out.printf("project  %s%n", review.project());
        System.out.printf("session  %s%n", Optional.ofNullable(review.session()).orElse("-"));
        System.out.printf("turn     %d  state=%s  elapsed=%ds%n", turn.n(), turn.state(), elapsed.toSeconds());
        if (review.plan() != null) {
            var lines = verdictLines(review.id());
            var last = lines.isEmpty() ? "none" : ((Json.Obj) Json.parse(lines.getLast())).str("verdict");
            var open = openIds(lastValidVerdict(review.id()));
            System.out.printf("round    %d/%d  last=%s  open=%s%n", turn.n(), review.plan().maxRounds(), last,
                    open.isEmpty() ? "-" : String.join(",", open));
        }
        if (!review.kind().equals("chore") && review.ide() != Ide.OFF) {
            System.out.printf("nav      %s%n", navMix(events.toolCalls()));
        }
        System.out.printf("tools    %d calls%s%n", events.toolCalls().size(),
                events.toolCalls().isEmpty() ? "" : "  last: " + events.toolCalls().getLast());
        System.out.printf("log      %s%n", log);
    }

    static void result(Flags f) throws IOException {
        var review = Reviews.find(f.positional().isEmpty() ? null : f.positional().getFirst());
        if (f.get("json").isPresent()) {
            if (review.plan() == null) throw new UserError("--json prints a plan verdict; review " + review.id() + " is not a plan");
            var lines = verdictLines(review.id());
            if (lines.isEmpty()) throw new UserError("review " + review.id() + " has no verdict yet");
            System.out.println(lines.getLast());
            return;
        }
        var n = f.get("turn").map(Integer::parseInt).orElse(review.turns().size());
        var turn = review.turns().stream().filter(t -> t.n() == n).findFirst()
                .orElseThrow(() -> new UserError("no turn " + n + " in review " + review.id()));
        var text = EventLog.read(Path.of(turn.log())).finalText();
        System.out.println(text.isBlank() ? "(no assistant text; turn state=" + turn.state() + ")" : text);
    }

    static void list() throws IOException {
        for (var r : Reviews.all().values()) {
            var last = r.turns().getLast();
            System.out.printf("%s  %-6s %-8s turns=%d  %s  %s%n", r.id(), r.kind(), last.state(), r.turns().size(), r.model(), r.title());
        }
    }

    // ---------------------------------------------------------------- running omp

    /// Owner rule: never more than one omp session at a time, across all reviews; likewise one agy session (agy's terms ask for human-paced use). An omp session and an agy chore may run side by side.
    static void ensureNoneRunning(Review review) throws IOException {
        var running = Reviews.all().values().stream()
                .filter(r -> r.running() && r.harness().name().equals(review.harness().name()))
                .map(Review::id).toList();
        if (!running.isEmpty()) {
            throw new UserError("another " + review.harness().name() + " session is running (" + String.join(", ", running)
                    + "); only one at a time. Wait for it to finish (xr status <id>).");
        }
    }

    /// Exclusive lock on STATE/<harness>.lock, held across processes: the check in [#ensureNoneRunning] and the start event must not interleave with another xr call from a different caller. The caller closes `lock.channel()` to release it.
    static FileLock launchLock(String harness) throws IOException {
        Files.createDirectories(STATE);
        var channel = FileChannel.open(STATE.resolve(harness + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        var lock = channel.tryLock();
        if (lock == null) {
            channel.close();
            throw new UserError("another xr launch on " + harness + " is starting; retry in a moment");
        }
        return lock;
    }

    static int runTurn(Review review, int n, String message, String thinking, String maxTime, boolean ide) throws IOException, InterruptedException {
        return runTurn(review, n, message, thinking, maxTime, ide, List.of());
    }

    /// `dispositions` are the answers to the open findings of a plan round; they are recorded with the turn's start.
    static int runTurn(Review review, int n, String message, String thinking, String maxTime, boolean ide, List<Disposition> dispositions)
            throws IOException, InterruptedException {
        var chore = review.kind().equals("chore");
        var runDir = Path.of(review.runDir());
        var log = runDir.resolve("turn-" + n + ".jsonl");
        var harness = review.harness();
        var lock = launchLock(harness.name());
        Process proc;
        String planSha = null;
        try {
            ensureNoneRunning(review);
            if (review.plan() != null) planSha = Chore.sha256(Files.readAllBytes(Path.of(review.plan().path())));
            // Every turn's prompt is kept as a file, so the run's whole prompt history can be read or handed to another tool.
            Files.writeString(runDir.resolve("turn-" + n + "-message.md"), message);
            writeRunConfig(runDir, Path.of(review.project()), review.kind(), ide); // every turn gets the current nudge and overlay
            var cmd = harness.command(review, n, runDir, message, thinking, maxTime, ide);

            var pb = new ProcessBuilder(cmd)
                    .directory(Path.of(review.project()).toFile())
                    .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile())) // omp reads piped stdin as the prompt otherwise
                    .redirectOutput(log.toFile())
                    .redirectError(runDir.resolve("turn-" + n + ".err").toFile());
            harness.env(pb.environment(), ide);

            if ("1".equals(System.getenv("XR_DRY_RUN"))) {
                var hold = System.getenv("XR_DRY_RUN_HOLD_MS"); // test hook: keep the launch lock while a concurrent xr call runs
                if (hold != null) Thread.sleep(Long.parseLong(hold));
                cmd.forEach(a -> System.out.println("argv: " + a));
                System.out.println("cwd: " + review.project());
                return 0;
            }
            proc = pb.start();
            var start = Map.<String, Object>of("ev", "start", "id", review.id(), "turn", n, "ts", Instant.now().toString(),
                    "pid", proc.pid(), "log", log.toString(), "thinking", thinking,
                    "addDirs", review.addDirs(), "ide", review.ide().key());
            var startEv = new LinkedHashMap<String, Object>(start);
            if (n == 1) {
                startEv.putAll(Map.of("model", review.model(), "thinking", review.thinking(), "project", review.project(),
                        "addDirs", review.addDirs(), "title", review.title(), "runDir", review.runDir(), "kind", review.kind(),
                        "harness", review.harnessName()));
                if (review.plan() != null) {
                    startEv.put("plan", review.plan().path());
                    startEv.put("loop", review.plan().loop());
                    startEv.put("maxRounds", review.plan().maxRounds());
                }
            }
            Reviews.append(startEv);
            if (!dispositions.isEmpty()) Reviews.append(dispositionsEvent(review.id(), n, dispositions));
        } finally {
            lock.channel().close(); // releases the launch lock
        }
        System.err.printf("xr: %s %s turn %d running (pid %d, log %s)%n", review.kind(), review.id(), n, proc.pid(), log);

        var exit = proc.waitFor();
        var events = harness.parse(runDir, n);
        var endEv = new LinkedHashMap<String, Object>(Map.of("ev", "end", "id", review.id(), "turn", n,
                "ts", Instant.now().toString(), "exit", exit));
        events.sessionId().ifPresent(s -> endEv.put("session", s));
        Reviews.append(endEv);

        System.out.printf("%s %s turn %d exit=%d tools=%d%s%n%n", review.kind(), review.id(), n, exit, events.toolCalls().size(),
                ide ? "  nav: " + navMix(events.toolCalls()) : "");
        var text = events.finalText();
        System.out.println(text.isBlank() ? "(no assistant text; see " + runDir.resolve("turn-" + n + ".err") + ")" : text);
        if (review.kind().equals("plan")) return planRound(review, n, exit, events, planSha);
        if (!chore) {
            return exit;
        }
        // The chore's own report is not trusted: xr checks the tree and runs the acceptance command itself.
        var verdict = Chore.verify(Path.of(review.project()), runDir, n);
        System.out.println();
        System.out.println(verdict.report());
        return exit == 0 && verdict.passed() ? 0 : 1;
    }

    /// Semantic (IDE symbol graph) vs text-search calls, so drift towards grep shows up after every turn.
    static String navMix(List<String> tools) {
        // Facade tools are labelled mcp__idea_facade4j_<tool> (see toolLabel); the older idea_<tool> names are kept for old logs.
        long semantic = tools.stream().filter(t -> t.contains("facade4j_symbol") || t.contains("facade4j_find")
                || t.contains("idea_symbol") || t.contains("idea_find")).count();
        long text = tools.stream().filter(t -> t.contains("facade4j_search_text") || t.contains("idea_search_text")
                || t.equals("grep") || t.equals("glob")).count();
        return "semantic=" + semantic + " text=" + text + (text > 2 * Math.max(1, semantic) ? "  (text-heavy)" : "");
    }

    static void writeRunConfig(Path runDir, Path project, String kind, boolean ide) throws IOException {
        // omp's default MCP startup window (250ms) is shorter than the facade's cold start.
        Files.writeString(runDir.resolve("overlay.yml"), "mcp:\n  startupTimeoutMs: 15000\n");
        var template = switch (kind) {
            case "impl" -> template("nudge-impl.md");
            case "chore" -> template("nudge-chore.md");
            case "plan" -> template("nudge-plan.md");
            default -> template("nudge.md");
        };
        // A template marks where the IDE part goes with {{IDE}}; without IDE tools the marker is dropped.
        var ideText = ide ? Files.readString(template("nudge-ide.md")).stripTrailing() : "";
        var nudge = Files.readString(template).replace("{{IDE}}", ideText).replaceAll("\n{3,}", "\n\n").stripTrailing() + "\n";
        Files.writeString(runDir.resolve("nudge.md"), nudge.replace("{{PROJECT}}", project.toString()));
    }

    /// Fails fast if omp renamed the flags xr depends on, instead of wasting a model turn.
    static void checkOmpFlags() throws IOException, InterruptedException {
        var help = exec(List.of("omp", "--help"));
        for (var flag : List.of("--model=", "--thinking=", "--mode=", "--resume=", "--config=", "--append-system-prompt=", "--max-time=",
                "--session-dir=")) {
            if (!help.contains(flag)) {
                throw new UserError("omp --help no longer lists " + flag + "; update Xr.java");
            }
        }
    }

    /// The mode asked for on the command line, else `fallback` (start defaults to auto; ask keeps the session's mode). It is stored as asked: XR_NO_IDE=1 only turns IDE tools off for this invocation (see [#ideOn]).
    static Ide requestedIde(Flags f, Ide fallback) {
        var asked = f.get("ide").map(Ide::parse);
        if (asked.isPresent() && asked.get() != Ide.OFF && "1".equals(System.getenv("XR_NO_IDE"))) {
            System.err.println("xr: XR_NO_IDE=1 overrides --ide " + asked.get().key() + "; running without IDE tools");
        }
        return asked.orElse(fallback);
    }

    /// Whether this turn gets IDE tools. `require` preflights and fails if IntelliJ is not ready. `auto` preflights only when a .mcp.json registers idea-facade4j, and otherwise runs without IDE tools after one warning.
    static boolean ideOn(Ide mode, Path project) throws IOException, InterruptedException {
        if ("1".equals(System.getenv("XR_NO_IDE")) || mode == Ide.OFF) return false;
        if (mode == Ide.REQUIRE) {
            IntelliJ.preflight(project);
            return true;
        }
        if (!facadeConfigured(project)) return false;
        try {
            IntelliJ.preflight(project);
            return true;
        } catch (UserError e) {
            System.err.println("xr: --ide auto: IntelliJ not ready (" + e.getMessage().lines().findFirst().orElse("")
                    + "); running without IDE tools");
            return false;
        }
    }

    /// Whether this turn gets IDE tools. A harness without IDE support runs without them, and `require` is an error.
    static boolean ideFor(Harness harness, Ide mode, Path project) throws IOException, InterruptedException {
        if (harness.supportsIde()) return ideOn(mode, project);
        if (mode == Ide.REQUIRE) throw new UserError(harness.name() + " runs without IDE tools; use --ide auto or off");
        return false;
    }

    /// True when .mcp.json in the project, or in a parent up to and including the git top-level, registers idea-facade4j.
    static boolean facadeConfigured(Path project) throws IOException {
        return facadeConfig(project).isPresent();
    }

    /// The .mcp.json that [#facadeConfigured] finds, searched the same way.
    static Optional<Path> facadeConfig(Path project) throws IOException {
        for (var dir = project; dir != null; dir = dir.getParent()) {
            var mcp = dir.resolve(".mcp.json");
            if (Files.isRegularFile(mcp) && Json.parse(Files.readString(mcp)) instanceof Json.Obj o
                    && o.get("mcpServers") instanceof Json.Obj servers && servers.get("idea-facade4j") != null) {
                return Optional.of(mcp);
            }
            if (Files.exists(dir.resolve(".git"))) break;
        }
        return Optional.empty();
    }

    // ---------------------------------------------------------------- state location and migration

    /// `$XDG_STATE_HOME`, or `~/.local/state` when it is unset or empty.
    static Path stateHome() {
        var xdg = System.getenv("XDG_STATE_HOME");
        return xdg == null || xdg.isEmpty() ? HOME.resolve(".local/state") : Path.of(xdg);
    }

    /// A nudge template in the xr home. The wrapper sets XR_HOME; it is read here, not in a static field, so that usage() still works without it.
    static Path template(String name) {
        var home = System.getenv("XR_HOME");
        if (home == null || home.isEmpty()) {
            throw new UserError("XR_HOME is not set; run xr through the xr wrapper (~/.local/bin/xr, see tools/xr/README.md)");
        }
        return Path.of(home).resolve(name);
    }

    /// The old state dirs, first existing one wins. XR_LEGACY_STATE (tests) replaces the list.
    static List<Path> legacyStateCandidates() {
        var env = System.getenv("XR_LEGACY_STATE");
        if (env != null && !env.isEmpty()) return List.of(Path.of(env));
        return List.of(HOME.resolve("depot/personal/dotfiles/home_dir/.claude/skills/xreview/state"),
                HOME.resolve(".claude/skills/xreview/state"));
    }

    /// Moves the legacy runs/ and reviews.jsonl into STATE once, then rewrites the legacy paths in reviews.jsonl. Never merges into a STATE that already has reviews.
    static void migrateLegacyState() throws IOException {
        if (Files.exists(STATE.resolve("migrated-from"))) return;
        Path legacy = null;
        for (var candidate : legacyStateCandidates()) {
            if (Files.isDirectory(candidate) && !candidate.toRealPath().equals(realPath(STATE))) {
                legacy = candidate;
                break;
            }
        }
        if (legacy == null) return;
        if (Files.isRegularFile(REVIEWS) && Files.size(REVIEWS) > 0) {
            throw new UserError("both " + legacy + " and " + REVIEWS + " hold state and there is no migrated-from marker; "
                    + "not merging. Move one of them aside and rerun.");
        }
        var legacyReal = legacy.toRealPath().toString();
        Files.createDirectories(STATE);
        for (var name : List.of("runs", "reviews.jsonl")) {
            var src = legacy.resolve(name);
            if (Files.exists(src)) moveTree(src, STATE.resolve(name));
        }
        if (Files.isRegularFile(REVIEWS)) {
            var rewritten = Files.readString(REVIEWS).replace(legacyReal, STATE.toString()).replace(legacy.toString(), STATE.toString());
            Files.writeString(REVIEWS, rewritten);
        }
        Files.writeString(STATE.resolve("migrated-from"), legacy + "\n");
        System.err.println("xr: migrated state from " + legacy + " to " + STATE);
    }

    static Path realPath(Path p) throws IOException {
        return Files.exists(p) ? p.toRealPath() : p.toAbsolutePath().normalize();
    }

    /// Files.move, or copy and delete when that fails across filesystems. A directory moves its entries one by one, so an existing target directory is merged into.
    static void moveTree(Path src, Path dst) throws IOException {
        if (Files.isDirectory(src)) {
            Files.createDirectories(dst);
            try (var entries = Files.list(src)) {
                for (var entry : entries.toList()) moveTree(entry, dst.resolve(entry.getFileName().toString()));
            }
            Files.delete(src);
            return;
        }
        try {
            Files.move(src, dst);
        } catch (IOException crossFilesystem) {
            Files.copy(src, dst);
            Files.delete(src);
        }
    }

    /// The disposition line shape: id, resolution, and an optional " - reason" tail (checked by [#dispositions]).
    static final java.util.regex.Pattern DISPOSITION = java.util.regex.Pattern.compile("([^:\\s]+):\\s*(\\S+)(?:\\s+-\\s*(.*))?");

    /// The `## Dispositions` lines of an `ask` message, checked against the open finding ids before any turn starts.
    static List<Disposition> dispositions(String message, List<String> open) {
        var lines = new ArrayList<String>();
        var section = "";
        var found = false;
        for (var line : message.lines().toList()) {
            if (line.startsWith("#")) {
                section = line.replaceFirst("^#+\\s*", "").strip().toLowerCase();
                found |= section.equals("dispositions");
            } else if (section.equals("dispositions") && !line.isBlank()) {
                lines.add(line.strip());
            }
        }
        if (!found) {
            if (open.isEmpty()) return List.of();
            throw new UserError("the message needs a \"## Dispositions\" section with one line per open finding: " + String.join(", ", open));
        }
        var out = new ArrayList<Disposition>();
        var seen = new java.util.HashSet<String>();
        for (var line : lines) {
            var m = DISPOSITION.matcher(line.startsWith("- ") ? line.substring(2).strip() : line);
            if (!m.matches()) {
                throw new UserError("a disposition line reads `<id>: accepted|rejected|superseded - <reason>`; got: " + line);
            }
            var id = m.group(1);
            var resolution = m.group(2);
            var reason = m.group(3) == null ? "" : m.group(3).strip();
            if (!List.of("accepted", "rejected", "superseded").contains(resolution)) {
                throw new UserError("unknown resolution '" + resolution + "' for " + id + "; valid: accepted, rejected, superseded");
            }
            if (reason.isEmpty()) throw new UserError(id + " has no reason after '" + resolution + " -'");
            if (!open.contains(id)) {
                throw new UserError(id + " is not an open finding (open: " + (open.isEmpty() ? "none" : String.join(", ", open)) + ")");
            }
            if (!seen.add(id)) throw new UserError(id + " has more than one disposition line");
            out.add(new Disposition(id, resolution, reason));
        }
        for (var id : open) {
            if (!seen.contains(id)) throw new UserError("no disposition for open finding " + id);
        }
        return List.copyOf(out);
    }

    /// The dispositions of an `ask` on a plan review, checked against the last valid verdict's findings. An accepted finding with an unchanged plan only warns.
    static List<Disposition> planDispositions(Review review, String message) throws IOException {
        var last = lastValidVerdict(review.id());
        var found = dispositions(message, openIds(last));
        var sha = Chore.sha256(Files.readAllBytes(Path.of(review.plan().path())));
        if (last.isPresent() && sha.equals(last.get().str("planSha256"))
                && found.stream().anyMatch(d -> d.resolution().equals("accepted"))) {
            System.err.println("xr: warning: a finding is accepted but " + review.plan().path() + " is unchanged since round "
                    + (int) last.get().num("turn") + "; check that the plan was revised");
        }
        return found;
    }

    /// The verdict events of one review, as the raw JSON lines of reviews.jsonl, in order.
    static List<String> verdictLines(String id) throws IOException {
        var out = new ArrayList<String>();
        if (!Files.exists(REVIEWS)) return out;
        for (var line : Files.readAllLines(REVIEWS)) {
            if (line.isBlank() || !(Json.parse(line) instanceof Json.Obj ev)) continue;
            if ("verdict".equals(ev.str("ev")) && id.equals(ev.str("id"))) out.add(line);
        }
        return out;
    }

    /// The last verdict event that is not malformed: the round whose findings are open.
    static Optional<Json.Obj> lastValidVerdict(String id) throws IOException {
        Optional<Json.Obj> last = Optional.empty();
        for (var line : verdictLines(id)) {
            var ev = (Json.Obj) Json.parse(line);
            if (!"MALFORMED".equals(ev.str("verdict"))) last = Optional.of(ev);
        }
        return last;
    }

    /// The ids of the findings in a verdict event; none when there is no valid verdict yet.
    static List<String> openIds(Optional<Json.Obj> verdict) {
        if (verdict.isEmpty() || !(verdict.get().get("findings") instanceof Json.Arr arr)) return List.of();
        return arr.items().stream().map(i -> ((Json.Obj) i).str("id")).toList();
    }

    /// The plan options of a plan review, read back from its turn-1 start event; null for every other review.
    static PlanSpec planSpecOf(Json.Obj ev) {
        if (ev.str("plan") == null) return null;
        var loop = ev.get("loop") instanceof Json.Bool b ? b.value() : true;
        return new PlanSpec(ev.str("plan"), loop, (int) ev.num("maxRounds"));
    }

    static LinkedHashMap<String, Object> findingJson(Finding f) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", f.id());
        m.put("severity", f.severity());
        m.put("claim", f.claim());
        m.put("evidence", f.evidence());
        m.put("required_change", f.requiredChange());
        return m;
    }

    static Map<String, Object> dispositionsEvent(String id, int turn, List<Disposition> items) {
        var ev = new LinkedHashMap<String, Object>();
        ev.put("ev", "dispositions");
        ev.put("id", id);
        ev.put("turn", turn);
        ev.put("items", items.stream().map(d -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", d.id());
            m.put("resolution", d.resolution());
            m.put("reason", d.reason());
            return m;
        }).toList());
        return ev;
    }

    /// After a plan turn: the verdict event (malformed ones included), the loop lines, and the exit code. 1 when the harness failed, 5 malformed, 6 a REVISE at the round limit.
    static int planRound(Review review, int n, int exit, TurnResult events, String planSha) throws IOException {
        if (exit != 0) return 1;
        var plan = review.plan();
        var ev = new LinkedHashMap<String, Object>();
        ev.put("ev", "verdict");
        ev.put("id", review.id());
        ev.put("turn", n);
        PlanVerdict verdict;
        try {
            verdict = PlanVerdict.parse(events.structured().map(Json::render).orElse(events.finalText()));
        } catch (MalformedVerdict e) {
            ev.put("verdict", "MALFORMED");
            ev.put("error", e.getMessage());
            ev.put("planSha256", planSha);
            Reviews.append(ev);
            System.out.println("verdict: MALFORMED (" + e.getMessage() + ")");
            return 5;
        }
        ev.put("verdict", PlanVerdict.label(verdict));
        ev.put("summary", verdict.summary());
        ev.put("findings", PlanVerdict.findingsOf(verdict).stream().map(Xr::findingJson).toList());
        ev.put("planSha256", planSha);
        Reviews.append(ev);
        System.out.println("verdict: " + PlanVerdict.label(verdict));
        if (!(verdict instanceof PlanVerdict.Revise) || !plan.loop()) return PlanVerdict.exitCode(verdict);
        var open = PlanVerdict.findingsOf(verdict).stream().map(Finding::id).toList();
        System.out.println("round " + n + "/" + plan.maxRounds() + "  open: " + String.join(",", open));
        if (n >= plan.maxRounds()) {
            System.out.println("round limit reached; the open findings go to the user");
            return 6;
        }
        System.out.println("next: xr ask " + review.id() + " @<dispositions file>");
        return 3;
    }

    /// `xr verdict-check <file>`: the verdict of a saved final answer, read the way `xr plan` reads one. Exit 0, 3, 4 or 5.
    static int verdictCheck(Flags f) throws IOException {
        if (f.positional().size() != 1) throw new UserError("verdict-check takes one file");
        var path = Path.of(f.positional().getFirst());
        if (!Files.isRegularFile(path)) throw new UserError("no such file: " + path);
        try {
            var verdict = PlanVerdict.parse(Files.readString(path));
            System.out.println(PlanVerdict.label(verdict) + "  " + verdict.summary());
            for (var finding : PlanVerdict.findingsOf(verdict)) {
                System.out.println("  " + finding.id() + " " + finding.severity() + ": " + finding.claim());
            }
            return PlanVerdict.exitCode(verdict);
        } catch (MalformedVerdict e) {
            System.out.println("MALFORMED  " + e.getMessage());
            return 5;
        }
    }

    static String readArg(String arg, boolean fileByDefault) throws IOException {
        if (arg.equals("-")) return new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
        if (arg.startsWith("@")) return Files.readString(Path.of(arg.substring(1)));
        return fileByDefault ? Files.readString(Path.of(arg)) : arg;
    }

    static String firstLine(String s) {
        var line = s.strip().lines().findFirst().orElse("review").replaceFirst("^#+\\s*", "");
        return line.length() > 80 ? line.substring(0, 80) : line;
    }

    static String exec(List<String> cmd) throws IOException, InterruptedException {
        var p = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile())).start();
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return out;
    }
}
