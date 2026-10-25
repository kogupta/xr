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
import java.util.stream.Collectors;

/// xr: drive a single reviewer or implementation session (omp, codex or claude) from one-shot shell calls.
///
/// Every launch requires an explicit, validated model and thinking level; nothing defaults.
/// State is an append-only event log (${XDG_STATE_HOME:-~/.local/state}/xr/reviews.jsonl) plus one omp JSON event log per turn.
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

    /// A chore runs in agy: no IDE, no thinking flag (the agy model id carries its effort), and xr checks the result
    /// itself after every turn (see [Chore#verify]).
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

    /// One IdeaFacade4J tool call over stdio: handshake, tools/call, print the text result. Exit 1 if the tool reports an error.
    /// `--project` fills the call's `project_path` when the json args leave it out.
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

    /// Owner rule: never more than one omp session at a time, across all reviews; likewise one agy session (agy's
    /// terms ask for human-paced use). An omp session and an agy chore may run side by side.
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

    // ---------------------------------------------------------------- harnesses

    /// The CLI that runs a turn: omp, codex or claude for reviews and impl sessions, agy for chores.
    sealed interface Harness permits Omp, Agy, Codex, Claude {
        /// "omp" | "agy" | "codex" | "claude", used in state and lock file names
        String name();

        /// argv for one turn; `ide` says whether this turn gets IDE tools
        List<String> command(Review review, int n, Path runDir, String message, String thinking, String maxTime, boolean ide)
                throws IOException;

        /// mutates the ProcessBuilder env
        void env(Map<String, String> env, boolean ide);

        /// the session id, final text and tool calls of turn N, read from turn-N.jsonl
        default TurnResult parse(Path runDir, int n) throws IOException {
            var events = EventLog.read(runDir.resolve("turn-" + n + ".jsonl"));
            return new TurnResult(events.sessionId(), events.finalText(), events.toolCalls());
        }

        /// the models this harness runs, with the thinking levels each accepts
        ModelCatalog catalog() throws IOException, InterruptedException;

        /// whether `--ide` can give a turn IDE tools
        boolean supportsIde();

        /// the harness named in state or in a `--model` prefix
        static Harness named(String name) {
            return switch (name) {
                case "omp" -> new Omp();
                case "agy" -> new Agy();
                case "codex" -> new Codex();
                case "claude" -> new Claude();
                default -> throw new UserError("unknown harness '" + name + "'; valid: omp, agy, codex, claude");
            };
        }
    }

    /// `structured` is the claude result event's structured_output object, when the turn has one.
    record TurnResult(Optional<String> sessionId, String finalText, List<String> toolCalls, Optional<Json> structured) {
        TurnResult(Optional<String> sessionId, String finalText, List<String> toolCalls) {
            this(sessionId, finalText, toolCalls, Optional.empty());
        }
    }

    record Omp() implements Harness {
        public String name() {
            return "omp";
        }

        public ModelCatalog catalog() throws IOException, InterruptedException {
            return ModelCatalog.load();
        }

        public boolean supportsIde() {
            return true;
        }

        public List<String> command(Review review, int n, Path runDir, String message, String thinking, String maxTime, boolean ide)
                throws IOException {
            var cmd = new ArrayList<>(List.of("omp", "-p", "--mode", "json",
                    "--model", review.model(), "--thinking", thinking,
                    "--config", runDir.resolve("overlay.yml").toString(),
                    "--append-system-prompt", Files.readString(runDir.resolve("nudge.md")),
                    "--max-time", maxTime));
            for (var d : review.addDirs().isEmpty() ? new String[0] : review.addDirs().split(",")) {
                cmd.addAll(List.of("--add-dir", d));
            }
            // Each run keeps its omp session in its own directory: in print mode omp otherwise continues the newest session for the working directory, so a new review or impl run landed inside the previous run's conversation (seen 2026-10-01). Runs created before this change have no such directory and keep resuming from omp's default one.
            var sessions = runDir.resolve("sessions");
            if (n == 1 || Files.isDirectory(sessions)) {
                Files.createDirectories(sessions);
                cmd.addAll(List.of("--session-dir", sessions.toString()));
            }
            if (review.session() != null) {
                cmd.addAll(List.of("--resume", review.session()));
            }
            cmd.add(message);
            return cmd;
        }

        public void env(Map<String, String> env, boolean ide) {
            if (ide) {
                env.put("IDEA_FACADE_INDEX_URL", IntelliJ.INDEX_URL);
                env.put("IDEA_FACADE_NATIVE_URL", IntelliJ.NATIVE_URL);
            }
        }
    }

    record Agy() implements Harness {
        public String name() {
            return "agy";
        }

        public ModelCatalog catalog() {
            throw new UserError("agy takes no thinking level (its model id carries the effort); see `xr agy-models`");
        }

        public boolean supportsIde() {
            return false;
        }

        /// agy has no system-prompt flag, so the nudge leads the first message; resumed turns go to the same conversation by id (never `-c`, which continues the workspace's newest one). `-p` takes the prompt as its value, so it comes last.
        public List<String> command(Review review, int n, Path runDir, String message, String thinking, String maxTime, boolean ide)
                throws IOException {
            var cmd = new ArrayList<>(List.of("agy", "--model", review.model(), "--output-format", "stream-json",
                    "--disable-slash-commands", "--print-timeout", maxTime));
            var prompt = message;
            if (review.session() != null) {
                cmd.addAll(List.of("--conversation", review.session()));
            } else {
                prompt = Files.readString(runDir.resolve("nudge.md")) + "\n---\n\n" + message;
            }
            cmd.addAll(List.of("-p", prompt));
            return cmd;
        }

        public void env(Map<String, String> env, boolean ide) {
        }
    }

    /// codex exec in JSON mode: read-only for reviews, workspace-write for impl. The nudge leads the first prompt, as it does for agy; resumed turns go to the same thread by id. Codex runs without IDE tools.
    record Codex() implements Harness {
        public String name() {
            return "codex";
        }

        /// The models in ~/.codex/models_cache.json that codex lists for selection, with the effort levels each supports.
        public ModelCatalog catalog() throws IOException {
            var file = HOME.resolve(".codex/models_cache.json");
            if (!Files.isRegularFile(file)) throw new UserError("no " + file + "; run codex once so it writes its model list");
            var models = new ArrayList<Model>();
            if (Json.parse(Files.readString(file)) instanceof Json.Obj root && root.get("models") instanceof Json.Arr list) {
                for (var item : list.items()) {
                    if (!(item instanceof Json.Obj m) || m.str("slug") == null || !"list".equals(m.str("visibility"))) continue;
                    var levels = new ArrayList<String>();
                    if (m.get("supported_reasoning_levels") instanceof Json.Arr arr) {
                        for (var level : arr.items()) {
                            if (level instanceof Json.Obj o && o.str("effort") != null) levels.add(o.str("effort"));
                        }
                    }
                    models.add(new Model(m.str("slug"), List.copyOf(levels)));
                }
            }
            return new ModelCatalog(List.copyOf(models));
        }

        public boolean supportsIde() {
            return false;
        }

        public List<String> command(Review review, int n, Path runDir, String message, String thinking, String maxTime, boolean ide)
                throws IOException {
            var sandbox = review.kind().equals("impl") ? "workspace-write" : "read-only";
            var last = runDir.resolve("turn-" + n + "-last.md").toString();
            var effort = "model_reasoning_effort=\"" + thinking + "\"";
            var schema = review.kind().equals("plan")
                    ? List.of("--output-schema", template("plan-verdict.schema.json").toAbsolutePath().toString())
                    : List.<String>of();
            if (review.session() == null) {
                var prompt = Files.readString(runDir.resolve("nudge.md")) + "\n---\n\n" + message;
                var cmd = new ArrayList<>(List.of("codex", "exec", "--json", "-s", sandbox, "-C", review.project(),
                        "--ignore-user-config", "--skip-git-repo-check", "-o", last, "-m", review.model(), "-c", effort));
                cmd.addAll(schema);
                cmd.add(prompt);
                return cmd;
            }
            // resume has no -s and no -C: the sandbox is a config override, and the process directory is the project
            var cmd = new ArrayList<>(List.of("codex", "exec", "resume", review.session(), "--json",
                    "-c", "sandbox_mode=\"" + sandbox + "\"", "--ignore-user-config", "--skip-git-repo-check", "-o", last,
                    "-m", review.model(), "-c", effort));
            cmd.addAll(schema);
            cmd.add(message);
            return cmd;
        }

        public void env(Map<String, String> env, boolean ide) {
        }

        /// The thread id from `thread.started`, the last agent message, and the command and MCP calls (labelled like omp's).
        public TurnResult parse(Path runDir, int n) throws IOException {
            var log = runDir.resolve("turn-" + n + ".jsonl");
            if (!Files.exists(log)) return new TurnResult(Optional.empty(), "", List.of());
            String session = null;
            var text = "";
            var tools = new ArrayList<String>();
            for (var line : Files.readAllLines(log)) {
                if (line.isBlank() || !line.startsWith("{")) continue;
                if (!(Json.parse(line) instanceof Json.Obj ev)) continue;
                switch (Optional.ofNullable(ev.str("type")).orElse("")) {
                    case "thread.started" -> session = ev.str("thread_id");
                    case "item.completed" -> {
                        if (ev.get("item") instanceof Json.Obj item) {
                            switch (Optional.ofNullable(item.str("type")).orElse("")) {
                                case "agent_message" -> text = Optional.ofNullable(item.str("text")).orElse(text);
                                case "command_execution" -> tools.add("Bash: " + item.str("command"));
                                case "mcp_tool_call" -> tools.add("mcp__" + item.str("server") + "_" + item.str("tool"));
                                default -> { }
                            }
                        }
                    }
                    default -> { }
                }
            }
            return new TurnResult(Optional.ofNullable(session), text, List.copyOf(tools));
        }
    }

    /// claude -p in stream-json. Every turn carries the same settings: hooks, plugins and the output style are off, and only the project's settings load. A review reads the repo and runs read-only git; impl may edit and runs the brief's `## Build` command. Deny rules win over the project's allow rules, so git writes and file edits stay blocked.
    record Claude() implements Harness {
        static final List<String> READ_ONLY_GIT = List.of("Bash(git diff:*)", "Bash(git log:*)", "Bash(git show:*)",
                "Bash(git status:*)", "Bash(git blame:*)");
        static final List<String> GIT_WRITES = List.of("Bash(git * --output*)", "Bash(git commit:*)", "Bash(git push:*)",
                "Bash(git checkout:*)", "Bash(git reset:*)", "Bash(git stash:*)", "Bash(git apply:*)", "Bash(git restore:*)");
        static final List<String> IDE_READ_ONLY = List.of("find", "symbol", "read_batch", "diagnostics", "test", "project_outline",
                "structural_search", "search_text", "idea_facade_status");
        static final List<String> LEVELS = List.of("low", "medium", "high", "xhigh", "max");

        public String name() {
            return "claude";
        }

        /// The aliases `claude --model` takes, each with the levels `claude --effort` takes.
        public ModelCatalog catalog() {
            return new ModelCatalog(List.of("opus", "sonnet", "haiku", "fable").stream().map(id -> new Model(id, LEVELS)).toList());
        }

        public boolean supportsIde() {
            return true;
        }

        public List<String> command(Review review, int n, Path runDir, String message, String thinking, String maxTime, boolean ide)
                throws IOException {
            var impl = review.kind().equals("impl");
            var tools = new ArrayList<>(List.of("Read", "Grep", "Glob", "Bash"));
            var allow = new ArrayList<>(READ_ONLY_GIT);
            var deny = new ArrayList<>(GIT_WRITES);
            if (impl) {
                tools.addAll(List.of("Edit", "Write", "NotebookEdit"));
                allow.add("Bash(" + build(Files.readString(runDir.resolve("brief.md"))) + ")");
            } else {
                deny.addAll(List.of("Edit", "Write", "NotebookEdit"));
            }
            var cmd = new ArrayList<>(List.of("claude", "-p", "--output-format", "stream-json", "--verbose",
                    "--permission-mode", impl ? "acceptEdits" : "dontAsk", "--permission-prompts", "none",
                    "--strict-mcp-config", "--settings", "{\"disableAllHooks\":true,\"outputStyle\":\"default\"}",
                    "--setting-sources", "project", "--model", review.model(), "--effort", thinking,
                    "--append-system-prompt", Files.readString(runDir.resolve("nudge.md")),
                    "--tools", String.join(",", tools)));
            if (review.kind().equals("plan")) {
                cmd.addAll(List.of("--json-schema", Files.readString(template("plan-verdict.schema.json"))));
            }
            if (ide) {
                cmd.addAll(List.of("--mcp-config", facadeConfig(Path.of(review.project())).orElseThrow().toString()));
                IDE_READ_ONLY.forEach(t -> allow.add("mcp__idea-facade4j__" + t));
                if (impl) List.of("refactor", "edit").forEach(t -> allow.add("mcp__idea-facade4j__" + t));
            }
            cmd.add("--allowedTools");
            cmd.addAll(allow);
            cmd.add("--disallowedTools");
            cmd.addAll(deny);
            if (review.session() != null) cmd.addAll(List.of("--resume", review.session()));
            cmd.add("--"); // the message follows `--` so the variadic flags above cannot take it
            cmd.add(message);
            return cmd;
        }

        public void env(Map<String, String> env, boolean ide) {
            env.keySet().removeIf(k -> k.equals("CLAUDECODE") || k.startsWith("CLAUDE_CODE_")); // the caller's session is not this one
            if (ide) {
                env.put("IDEA_FACADE_INDEX_URL", IntelliJ.INDEX_URL);
                env.put("IDEA_FACADE_NATIVE_URL", IntelliJ.NATIVE_URL);
            }
        }

        /// The session id from the init event, the result text (else the last assistant text), and the tool calls.
        public TurnResult parse(Path runDir, int n) throws IOException {
            var log = runDir.resolve("turn-" + n + ".jsonl");
            if (!Files.exists(log)) return new TurnResult(Optional.empty(), "", List.of());
            String session = null;
            String result = null;
            Json structured = null;
            var text = "";
            var tools = new ArrayList<String>();
            for (var line : Files.readAllLines(log)) {
                if (line.isBlank() || !line.startsWith("{")) continue;
                if (!(Json.parse(line) instanceof Json.Obj ev)) continue;
                if (ev.str("session_id") != null) session = ev.str("session_id");
                switch (Optional.ofNullable(ev.str("type")).orElse("")) {
                    case "assistant" -> {
                        if (ev.get("message") instanceof Json.Obj msg && msg.get("content") instanceof Json.Arr parts) {
                            for (var part : parts.items()) {
                                if (!(part instanceof Json.Obj block)) continue;
                                switch (Optional.ofNullable(block.str("type")).orElse("")) {
                                    case "text" -> {
                                        if (block.str("text") != null && !block.str("text").isBlank()) text = block.str("text");
                                    }
                                    case "tool_use" -> tools.add(toolLabel(block));
                                    default -> { }
                                }
                            }
                        }
                    }
                    case "result" -> {
                        result = ev.str("result");
                        if (ev.get("structured_output") instanceof Json.Obj so) structured = so;
                    }
                    default -> { }
                }
            }
            return new TurnResult(Optional.ofNullable(session), result != null && !result.isBlank() ? result : text, List.copyOf(tools),
                    Optional.ofNullable(structured));
        }

        /// `Bash: <command>`, or the tool name; an IDE facade call is labelled as omp labels it (mcp__idea_facade4j_<tool>).
        static String toolLabel(Json.Obj block) {
            var name = Optional.ofNullable(block.str("name")).orElse("?");
            if (name.equals("Bash") && block.get("input") instanceof Json.Obj input && input.str("command") != null) {
                return "Bash: " + input.str("command");
            }
            return name.replace("__idea-facade4j__", "__idea-facade4j_");
        }

        /// The `## Build` command of a brief: the first non-blank line under the heading, with backticks and fences dropped.
        static String build(String brief) {
            var section = "";
            var inFence = false;
            for (var line : brief.lines().toList()) {
                if (line.strip().startsWith("```")) {
                    inFence = !inFence;
                    continue;
                }
                if (!inFence && line.startsWith("#")) {
                    section = line.replaceFirst("^#+\\s*", "").strip().toLowerCase();
                    continue;
                }
                var text = line.strip().replace("`", "").strip();
                if (section.equals("build") && !text.isEmpty()) return text;
            }
            throw new UserError("a claude impl brief needs a \"## Build\" section with the build and test command");
        }
    }

    /// `--model` as typed: `<harness>:<model>` names the harness, a bare id (`provider/id`) names none.
    record ModelArg(Optional<String> harness, String model) {
        static ModelArg parse(String arg) {
            var colon = arg.indexOf(':');
            var slash = arg.indexOf('/');
            if (colon < 0 || (slash >= 0 && slash < colon)) return new ModelArg(Optional.empty(), arg);
            var harness = arg.substring(0, colon);
            if (!List.of("omp", "agy", "codex", "claude").contains(harness)) {
                throw new UserError("unknown harness '" + harness + "'; valid: omp, agy, codex, claude");
            }
            return new ModelArg(Optional.of(harness), arg.substring(colon + 1));
        }

        /// The model id without its prefix; a prefix must name the harness that this command runs.
        String forHarness(String want) {
            if (harness.isPresent() && !harness.get().equals(want)) {
                throw new UserError("--model " + harness.get() + ":" + model + " does not match this command; it takes " + want + ": or a bare id");
            }
            return model;
        }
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

    // ---------------------------------------------------------------- model catalog

    record Model(String id, List<String> thinking) {}

    record ModelCatalog(List<Model> models) {
        static ModelCatalog load() throws IOException, InterruptedException {
            // omp colours its table even when piped; strip ANSI SGR codes before parsing
            var out = exec(List.of("omp", "models")).replaceAll("\u001B\\[[0-9;]*m", "");
            var models = new ArrayList<Model>();
            String provider = null;
            for (var line : out.split("\n")) {
                var header = line.strip();
                if (header.matches("[\\w.-]+ \\(\\d+\\)")) {
                    provider = header.substring(0, header.indexOf(' '));
                } else if (provider != null && line.startsWith("│")) {
                    var cols = line.split("│");
                    if (cols.length < 5) continue;
                    var name = cols[1].strip();
                    if (name.isEmpty() || name.equals("model")) continue;
                    var levels = List.of(cols[4].strip().split(",")).stream().map(String::strip).filter(s -> !s.isEmpty()).toList();
                    models.add(new Model(provider + "/" + name, levels));
                }
            }
            return new ModelCatalog(List.copyOf(models));
        }

        /// Exact provider/id, or a bare id when it is unique; anything else lists valid choices.
        Model resolve(String requested, String thinking) {
            var matches = models.stream()
                    .filter(m -> m.id().equals(requested) || m.id().endsWith("/" + requested))
                    .toList();
            if (matches.size() != 1) {
                throw new UserError("unknown or ambiguous model '" + requested + "'. valid:\n  "
                        + models.stream().map(Model::id).collect(Collectors.joining("\n  ")));
            }
            var model = matches.getFirst();
            if (!model.thinking().contains(thinking)) {
                throw new UserError("thinking '" + thinking + "' not supported by " + model.id() + "; valid: " + String.join(",", model.thinking()));
            }
            return model;
        }
    }

    /// The mode asked for on the command line, else `fallback` (start defaults to auto; ask keeps the session's mode).
    /// It is stored as asked: XR_NO_IDE=1 only turns IDE tools off for this invocation (see [#ideOn]).
    static Ide requestedIde(Flags f, Ide fallback) {
        var asked = f.get("ide").map(Ide::parse);
        if (asked.isPresent() && asked.get() != Ide.OFF && "1".equals(System.getenv("XR_NO_IDE"))) {
            System.err.println("xr: XR_NO_IDE=1 overrides --ide " + asked.get().key() + "; running without IDE tools");
        }
        return asked.orElse(fallback);
    }

    /// Whether this turn gets IDE tools. `require` preflights and fails if IntelliJ is not ready. `auto` preflights only
    /// when a .mcp.json registers idea-facade4j, and otherwise runs without IDE tools after one warning.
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

    // ---------------------------------------------------------------- IntelliJ preflight

    /// Verifies, before any model turn is spent, that IntelliJ is up, the project is open and indexed,
    /// and the facade starts against it. Every failure names the fix.
    static final class IntelliJ {
        static final String INDEX_URL = System.getenv().getOrDefault("XR_INDEX_URL", "http://127.0.0.1:29170/index-mcp/streamable-http");
        static final String NATIVE_URL = System.getenv().getOrDefault("XR_NATIVE_URL", "http://127.0.0.1:64342/stream");
        static final Path FACADE = HOME.resolve("depot/personal/local-ai-tools/servers/IdeaFacade4J/bin/idea-facade4j");
        static final Duration INDEX_WAIT = Duration.ofMinutes(3);

        static void preflight(Path project) throws IOException, InterruptedException {
            if (!project.isAbsolute() || !Files.isDirectory(project)) {
                throw new UserError("project must be an existing absolute directory: " + project);
            }
            var index = HttpMcp.connect(INDEX_URL, "IntelliJ Index MCP",
                    "is IntelliJ running with Settings › Tools › Index MCP Server enabled?");
            HttpMcp.connect(NATIVE_URL, "IntelliJ native MCP", "enable Settings › Tools › MCP Server in IntelliJ");

            var status = index.call("ide_project_status", Map.of("project_path", project.toString()));
            if (status.isError()) {
                var detail = status.json() instanceof Json.Obj o ? o : null;
                var msg = new StringBuilder(project + " is not an open IntelliJ project");
                if (detail != null) {
                    Optional.ofNullable(detail.str("message")).ifPresent(m -> msg.append("\n  ").append(m));
                    Optional.ofNullable(detail.str("hint")).ifPresent(h -> msg.append("\n  hint: ").append(h));
                    if (detail.get("available_projects") instanceof Json.Arr open) {
                        msg.append("\n  open in IntelliJ (pass one of these, or a module path inside one):");
                        open.items().forEach(p -> {
                            if (p instanceof Json.Obj po) msg.append("\n    ").append(po.str("path"));
                        });
                    }
                } else {
                    msg.append(": ").append(status.text());
                }
                throw new UserError(msg.toString());
            }

            var deadline = Instant.now().plus(INDEX_WAIT);
            while (true) {
                var idx = index.call("ide_index_status", Map.of("project_path", project.toString()));
                var busy = idx.json() instanceof Json.Obj o
                        && (o.get("isDumbMode") instanceof Json.Bool(var d) && d || o.get("isIndexing") instanceof Json.Bool(var i) && i);
                if (!busy) break;
                if (Instant.now().isAfter(deadline)) {
                    throw new UserError("IntelliJ is still indexing " + project + " after " + INDEX_WAIT.toMinutes() + "m; retry when indexing finishes");
                }
                System.err.println("xr: IntelliJ is indexing; waiting...");
                Thread.sleep(3000);
            }
            probeFacade(project);
        }

        /// Starts the facade exactly as omp will, and completes an MCP handshake + tools/list.
        static void probeFacade(Path project) throws IOException, InterruptedException {
            if (!Files.isExecutable(FACADE)) {
                throw new UserError("IdeaFacade4J launcher missing: " + FACADE + " (build it with ./mvnw package)");
            }
            var err = Files.createTempFile("xr-facade", ".err");
            var pb = new ProcessBuilder(FACADE.toString()).redirectError(err.toFile());
            pb.environment().put("IDEA_FACADE_INDEX_URL", INDEX_URL);
            pb.environment().put("IDEA_FACADE_NATIVE_URL", NATIVE_URL);
            var proc = pb.start();
            try (var in = proc.inputReader(StandardCharsets.UTF_8); var out = proc.outputWriter(StandardCharsets.UTF_8)) {
                out.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"xr-preflight\",\"version\":\"1\"}}}\n");
                out.write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n");
                out.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}\n");
                out.flush();
                var reader = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor().submit(() -> {
                    String line;
                    while ((line = in.readLine()) != null) {
                        if (Json.parse(line) instanceof Json.Obj m && m.num("id") == 2) return m;
                    }
                    return null;
                });
                Json.Obj reply;
                try {
                    reply = reader.get(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (java.util.concurrent.TimeoutException e) {
                    throw new UserError("IdeaFacade4J did not answer tools/list within 30s; stderr: " + tail(err));
                } catch (java.util.concurrent.ExecutionException e) {
                    throw new UserError("IdeaFacade4J sent unreadable output: " + e.getCause().getMessage());
                }
                if (reply == null) {
                    throw new UserError(facadeCrash(tail(err)));
                }
                if (!(reply.get("result") instanceof Json.Obj r) || !(r.get("tools") instanceof Json.Arr tools) || tools.items().isEmpty()) {
                    throw new UserError("IdeaFacade4J returned no tools");
                }
            } finally {
                proc.destroy();
                Files.deleteIfExists(err);
            }
        }

        static String facadeCrash(String stderr) {
            var m = java.util.regex.Pattern.compile("unknown upstream tool '([\\w-]+)'").matcher(stderr);
            if (m.find()) {
                var tool = m.group(1);
                var where = tool.startsWith("ide_") ? "Settings › Tools › Index MCP Server › Exposed Tools" : "Settings › Tools › MCP Server";
                return "IdeaFacade4J exited: IntelliJ does not expose '" + tool + "'. Enable it in " + where + " (then rerun; more may follow)";
            }
            return "IdeaFacade4J exited during startup: " + stderr;
        }

        static String tail(Path p) throws IOException {
            var lines = Files.readAllLines(p).stream().filter(l -> !l.startsWith("SLF4J")).toList();
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 5), lines.size()));
        }
    }

    record ToolResult(boolean isError, String text) {
        Json json() {
            try {
                return Json.parse(text);
            } catch (RuntimeException e) {
                return new Json.Str(text);
            }
        }
    }

    /// Minimal streamable-HTTP MCP client: initialize once, then tools/call. Handles JSON and SSE replies.
    record HttpMcp(java.net.http.HttpClient client, java.net.URI uri, String sessionId, String label) {
        static HttpMcp connect(String url, String label, String fix) throws IOException, InterruptedException {
            var client = java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            var probe = new HttpMcp(client, java.net.URI.create(url), null, label);
            java.net.http.HttpResponse<String> resp;
            try {
                resp = probe.post("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"xr-preflight\",\"version\":\"1\"}}}");
            } catch (IOException e) {
                throw new UserError(label + " not reachable at " + url + " (" + e.getClass().getSimpleName() + "); " + fix);
            }
            if (resp.statusCode() / 100 != 2) {
                throw new UserError(label + " at " + url + " answered HTTP " + resp.statusCode() + "; " + fix);
            }
            var mcp = new HttpMcp(client, probe.uri(), resp.headers().firstValue("mcp-session-id").orElse(null), label);
            mcp.post("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
            return mcp;
        }

        ToolResult call(String tool, Map<String, Object> args) throws IOException, InterruptedException {
            var body = Json.write(Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/call",
                    "params", Map.of("name", tool, "arguments", args)));
            var resp = post(body);
            var reply = resp.body().lines()
                    .map(l -> l.startsWith("data:") ? l.substring(5).strip() : l.strip())
                    .filter(l -> l.startsWith("{"))
                    .map(Json::parse)
                    .filter(j -> j instanceof Json.Obj o && o.get("id") != null)
                    .findFirst()
                    .orElseThrow(() -> new UserError(label + " gave no reply to " + tool + " (HTTP " + resp.statusCode() + ")"));
            var obj = (Json.Obj) reply;
            if (obj.get("error") instanceof Json.Obj e) {
                throw new UserError(label + " rejected " + tool + ": " + e.str("message") + " (tool disabled in IntelliJ settings?)");
            }
            if (!(obj.get("result") instanceof Json.Obj r)) {
                throw new UserError(label + " sent a malformed reply to " + tool);
            }
            var text = r.get("content") instanceof Json.Arr parts
                    ? parts.items().stream().filter(p -> p instanceof Json.Obj).map(p -> ((Json.Obj) p).str("text"))
                    .filter(java.util.Objects::nonNull).collect(Collectors.joining("\n"))
                    : "";
            return new ToolResult(r.get("isError") instanceof Json.Bool(var b) && b, text);
        }

        java.net.http.HttpResponse<String> post(String body) throws IOException, InterruptedException {
            var req = java.net.http.HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body));
            if (sessionId != null) req.header("Mcp-Session-Id", sessionId);
            return client.send(req.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        }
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

    /// Moves the legacy runs/ and reviews.jsonl into STATE once, then rewrites the legacy paths in reviews.jsonl.
    /// Never merges into a STATE that already has reviews.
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

    // ---------------------------------------------------------------- review state

    /// `--ide auto|require|off`: whether a turn gets IDE tools (see [#ideOn]). Stored per session in lowercase.
    enum Ide {
        AUTO, REQUIRE, OFF;

        static Ide parse(String value) {
            return switch (value) {
                case "auto" -> AUTO;
                case "require" -> REQUIRE;
                case "off" -> OFF;
                default -> throw new UserError("unknown --ide '" + value + "'; valid: auto, require, off");
            };
        }

        String key() {
            return name().toLowerCase();
        }
    }

    record Turn(int n, String started, String ended, Integer exit, long pid, String log, String thinking) {
        String state() {
            if (ended != null) return exit != null && exit == 0 ? "done" : "failed";
            return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) ? "running" : "died";
        }
    }

    /// A review or an implementation session (`kind`): one harness session, many turns.
    record Review(String id, String kind, String harnessName, String model, String thinking, String project, String addDirs, Ide ide,
                  String title, String runDir, String session, List<Turn> turns, PlanSpec plan) {
        Review(String id, String kind, String harnessName, String model, String thinking, String project, String addDirs, Ide ide,
               String title, String runDir, String session, List<Turn> turns) {
            this(id, kind, harnessName, model, thinking, project, addDirs, ide, title, runDir, session, turns, null);
        }

        boolean running() {
            return !turns.isEmpty() && turns.getLast().state().equals("running");
        }

        String defaultMaxTime() {
            return switch (kind) {
                case "impl" -> DEFAULT_IMPL_MAX_TIME;
                case "chore" -> DEFAULT_CHORE_MAX_TIME;
                default -> DEFAULT_MAX_TIME;
            };
        }

        /// The CLI that runs this session, as named in state.
        Harness harness() {
            return Harness.named(harnessName);
        }

        Review withAddDirs(String dirs) {
            return new Review(id, kind, harnessName, model, thinking, project, dirs, ide, title, runDir, session, turns, plan);
        }

        Review withIde(Ide mode) {
            return new Review(id, kind, harnessName, model, thinking, project, addDirs, mode, title, runDir, session, turns, plan);
        }

        Review withSession(String s) {
            return new Review(id, kind, harnessName, model, thinking, project, addDirs, ide, title, runDir, s, turns, plan);
        }
    }

    static final class Reviews {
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

    // ---------------------------------------------------------------- omp event log

    record EventLog(Optional<String> sessionId, List<String> toolCalls, String finalText) {
        static EventLog read(Path log) throws IOException {
            if (!Files.exists(log)) return new EventLog(Optional.empty(), List.of(), "");
            String session = null;
            var tools = new ArrayList<String>();
            var text = "";
            for (var line : Files.readAllLines(log)) {
                if (line.isBlank() || !line.startsWith("{")) continue;
                if (!(Json.parse(line) instanceof Json.Obj ev)) continue;
                // agy stream-json: init carries the conversation id, a tool step is reported ACTIVE then DONE (count
                // the DONE), and result carries the whole final response.
                switch (Optional.ofNullable(ev.str("event")).orElse("")) {
                    case "init" -> session = ev.str("conversation_id");
                    case "step_update" -> {
                        if (ev.get("step_update") instanceof Json.Obj step && "tool".equals(step.str("step_type"))
                                && "DONE".equals(step.str("state"))) {
                            tools.add(agyToolLabel(step));
                        }
                    }
                    case "result" -> {
                        if (ev.get("result") instanceof Json.Obj r && r.str("response") != null) text = r.str("response");
                    }
                    default -> { }
                }
                switch (Optional.ofNullable(ev.str("type")).orElse("")) {
                    case "session" -> session = ev.str("id");
                    case "tool_execution_start" -> tools.add(toolLabel(ev));
                    case "message_end" -> {
                        if (ev.get("message") instanceof Json.Obj msg && "assistant".equals(msg.str("role"))) {
                            var t = assistantText(msg);
                            if (!t.isBlank()) text = t;
                        }
                    }
                    default -> { }
                }
            }
            return new EventLog(Optional.ofNullable(session), List.copyOf(tools), text);
        }

        /// omp invokes MCP tools as read (schema) / write (call) on xd://mcp__<server>_<tool>; label those by tool and op.
        static String toolLabel(Json.Obj ev) {
            var name = Optional.ofNullable(ev.str("toolName")).orElse("?");
            if (!(ev.get("args") instanceof Json.Obj args) || args.str("path") == null || !args.str("path").startsWith("xd://")) {
                return name;
            }
            var target = args.str("path").substring("xd://".length());
            if (!name.equals("write") || args.str("content") == null) {
                return target + " (" + name + ")";
            }
            try {
                return Json.parse(args.str("content")) instanceof Json.Obj call && call.str("op") != null
                        ? target + " op=" + call.str("op") : target;
            } catch (RuntimeException e) {
                return target;
            }
        }

        /// `run_command: <command line>`, `write_to_file: <target>`, or just the tool name.
        static String agyToolLabel(Json.Obj step) {
            var name = Optional.ofNullable(step.str("tool_name")).orElse("?");
            if (!(step.get("tool_info") instanceof Json.Obj info) || !(info.get("parameters") instanceof Json.Obj p)) return name;
            var detail = Optional.ofNullable(p.str("CommandLine")).or(() -> Optional.ofNullable(p.str("TargetFile")))
                    .or(() -> Optional.ofNullable(p.str("AbsolutePath")));
            return detail.map(d -> name + ": " + (d.length() > 100 ? d.substring(0, 100) + "…" : d)).orElse(name);
        }

        static String assistantText(Json.Obj msg) {
            if (!(msg.get("content") instanceof Json.Arr parts)) return "";
            return parts.items().stream()
                    .filter(p -> p instanceof Json.Obj o && "text".equals(o.str("type")))
                    .map(p -> ((Json.Obj) p).str("text"))
                    .collect(Collectors.joining("\n"));
        }
    }

    // ---------------------------------------------------------------- chores (agy)

    /// `agy models` prints `<id>\t<label>` lines after a "Fetching…" banner.
    static final class AgyModels {
        static List<String> load() throws IOException, InterruptedException {
            var models = exec(List.of("agy", "models")).lines()
                    .filter(l -> l.contains("\t")).map(l -> l.substring(0, l.indexOf('\t')).strip()).toList();
            if (models.isEmpty()) throw new UserError("`agy models` listed no models; is agy logged in?");
            return models;
        }
    }

    /// A chore brief's machine-checked parts: the files it may change (`## Files`, one path or glob per bullet,
    /// relative to the project) and the command that proves it done (`## Acceptance`, the first fenced block).
    record Chore(List<String> files, String acceptance) {

        static Chore parse(String brief) {
            var files = new ArrayList<String>();
            String acceptance = null;
            String section = "";
            var fence = new StringBuilder();
            var inFence = false;
            for (var line : brief.lines().toList()) {
                if (!inFence && line.startsWith("#")) {
                    section = line.replaceFirst("^#+\\s*", "").strip().toLowerCase();
                    continue;
                }
                if (section.equals("files") && line.strip().startsWith("- ")) {
                    files.add(line.strip().substring(2).strip().replace("`", ""));
                } else if (section.equals("acceptance") && acceptance == null && line.strip().startsWith("```")) {
                    if (inFence) {
                        acceptance = fence.toString();
                    }
                    inFence = !inFence;
                } else if (inFence) {
                    fence.append(line).append('\n');
                }
            }
            if (files.isEmpty()) {
                throw new UserError("the brief needs a \"## Files\" section listing, one per \"- \" bullet, every path or glob the chore may change");
            }
            if (acceptance == null || acceptance.isBlank()) {
                throw new UserError("the brief needs a \"## Acceptance\" section with a fenced shell block that exits 0 when the chore is done");
            }
            for (var f : files) {
                if (f.startsWith("/") || f.contains("..")) throw new UserError("Files entries are project-relative: " + f);
            }
            return new Chore(List.copyOf(files), acceptance);
        }

        boolean allows(String path) {
            var p = Path.of(path);
            return files.stream().anyMatch(g -> g.equals(path)
                    || java.nio.file.FileSystems.getDefault().getPathMatcher("glob:" + g).matches(p));
        }

        /// The tree before the chore: HEAD, branch, and a content hash of every path git reports as changed, so a
        /// chore that starts on a dirty tree (an uncommitted brief, say) is judged only by what it changed itself.
        record Baseline(String head, String branch, Map<String, String> dirty) {
            static Baseline capture(Path project) throws IOException, InterruptedException {
                var head = git(project, "rev-parse", "HEAD");
                if (head.startsWith("fatal")) throw new UserError(project + " is not a git repository with a commit");
                return new Baseline(head, git(project, "rev-parse", "--abbrev-ref", "HEAD"), dirtyHashes(project));
            }

            void save(Path runDir) throws IOException {
                Files.writeString(runDir.resolve("baseline.json"),
                        Json.write(Map.of("head", head, "branch", branch, "dirty", dirty)));
            }

            static Baseline load(Path runDir) throws IOException {
                var o = (Json.Obj) Json.parse(Files.readString(runDir.resolve("baseline.json")));
                var dirty = new LinkedHashMap<String, String>();
                ((Json.Obj) o.get("dirty")).fields().forEach((k, v) -> dirty.put(k, ((Json.Str) v).value()));
                return new Baseline(o.str("head"), o.str("branch"), dirty);
            }
        }

        record Verdict(boolean passed, String report) {}

        /// HEAD and branch unchanged, nothing outside `## Files` changed since the baseline, and the acceptance
        /// command exits 0 within [#ACCEPTANCE_TIMEOUT]. Its output goes to `turn-N-acceptance.log`.
        static Verdict verify(Path project, Path runDir, int n) throws IOException, InterruptedException {
            var spec = parse(Files.readString(runDir.resolve("brief.md")));
            var base = Baseline.load(runDir);
            var lines = new ArrayList<String>();
            var ok = true;

            var head = git(project, "rev-parse", "HEAD");
            var branch = git(project, "rev-parse", "--abbrev-ref", "HEAD");
            if (!head.equals(base.head()) || !branch.equals(base.branch())) {
                ok = false;
                lines.add("FAIL head/branch moved: " + base.branch() + "@" + abbrev(base.head()) + " -> " + branch + "@" + abbrev(head));
            } else {
                lines.add("ok   head/branch unchanged: " + branch + "@" + abbrev(head));
            }

            var now = dirtyHashes(project);
            var changed = new java.util.TreeSet<String>();
            now.forEach((p, h) -> {
                if (!h.equals(base.dirty().get(p))) changed.add(p);
            });
            base.dirty().keySet().stream().filter(p -> !now.containsKey(p)).forEach(changed::add); // reverted to HEAD
            var outside = changed.stream().filter(p -> !spec.allows(p)).toList();
            if (!outside.isEmpty()) {
                ok = false;
                lines.add("FAIL changed outside Files: " + String.join(", ", outside));
            }
            lines.add((outside.isEmpty() ? "ok   " : "     ") + "changed " + changed.size() + " file(s)"
                    + (changed.isEmpty() ? "" : ": " + String.join(", ", changed)));

            var accLog = runDir.resolve("turn-" + n + "-acceptance.log");
            var proc = new ProcessBuilder("bash", "-c", spec.acceptance()).directory(project.toFile())
                    .redirectErrorStream(true).redirectOutput(accLog.toFile())
                    .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile())).start();
            String acc;
            if (!proc.waitFor(ACCEPTANCE_TIMEOUT.toSeconds(), java.util.concurrent.TimeUnit.SECONDS)) {
                proc.descendants().forEach(ProcessHandle::destroyForcibly);
                proc.destroyForcibly();
                ok = false;
                acc = "FAIL acceptance timed out after " + ACCEPTANCE_TIMEOUT.toMinutes() + "m";
            } else if (proc.exitValue() != 0) {
                ok = false;
                acc = "FAIL acceptance exit " + proc.exitValue();
            } else {
                acc = "ok   acceptance exit 0";
            }
            var out = Files.readAllLines(accLog);
            lines.add(acc + "  (" + accLog + ")");
            out.subList(Math.max(0, out.size() - 15), out.size()).forEach(l -> lines.add("     | " + l));

            lines.addFirst("verify: " + (ok ? "PASSED" : "FAILED"));
            return new Verdict(ok, String.join("\n", lines));
        }

        /// Every path `git status` reports (untracked included), with a hash of its content or "deleted".
        static Map<String, String> dirtyHashes(Path project) throws IOException, InterruptedException {
            var p = new ProcessBuilder("git", "status", "--porcelain=v1", "-z", "--untracked-files=all")
                    .directory(project.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            var raw = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            var paths = new ArrayList<String>();
            var entries = raw.split("\0");
            for (int i = 0; i < entries.length; i++) {
                var e = entries[i];
                if (e.length() < 4) continue;
                paths.add(e.substring(3));
                if (e.charAt(0) == 'R' || e.charAt(0) == 'C') paths.add(entries[++i]); // the rename's source follows
            }
            var out = new java.util.TreeMap<String, String>();
            for (var path : paths) {
                var file = project.resolve(path);
                out.put(path, Files.isRegularFile(file) ? sha256(Files.readAllBytes(file)) : "deleted");
            }
            return out;
        }

        static String sha256(byte[] bytes) {
            try {
                return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        static String git(Path project, String... args) throws IOException, InterruptedException {
            var cmd = new ArrayList<>(List.of("git", "-C", project.toString()));
            cmd.addAll(List.of(args));
            return exec(cmd).strip();
        }

        static String abbrev(String sha) {
            return sha.length() > 10 ? sha.substring(0, 10) : sha;
        }
    }

    // ---------------------------------------------------------------- plan reviews

    /// `xr plan` options: the plan file the reviewer reads (absolute), whether a REVISE starts another round, and the round limit.
    record PlanSpec(String path, boolean loop, int maxRounds) {
        static PlanSpec parse(Flags f) {
            var plan = Path.of(f.required("plan", "absolute path of the plan file to review")).toAbsolutePath().normalize();
            if (!Files.isRegularFile(plan)) throw new UserError("--plan must be an existing file: " + plan);
            var rounds = f.get("max-rounds").map(PlanSpec::rounds).orElse(5);
            return new PlanSpec(plan.toString(), f.get("no-loop").isEmpty(), rounds);
        }

        static int rounds(String value) {
            int n;
            try {
                n = Integer.parseInt(value);
            } catch (NumberFormatException e) {
                throw new UserError("--max-rounds must be an integer: " + value);
            }
            if (n < 1) throw new UserError("--max-rounds must be at least 1: " + value);
            return n;
        }
    }

    /// The verdict a plan reviewer ends its answer with (nudge-plan.md, plan-verdict.schema.json). Text that does not parse into one of these is malformed and is never read as AGREE.
    sealed interface PlanVerdict permits Agree, Revise, Blocked {
        String summary();

        /// The whole text when it is one JSON object, else the last fenced json block of it.
        static PlanVerdict parse(String text) {
            var obj = object(text);
            var verdict = field(obj, "verdict");
            var summary = field(obj, "summary");
            var findings = findings(obj);
            return switch (verdict) {
                case "AGREE" -> {
                    if (!findings.isEmpty()) throw malformed("AGREE with " + findings.size() + " finding(s)");
                    yield new Agree(summary);
                }
                case "REVISE" -> {
                    if (findings.isEmpty()) throw malformed("REVISE with no findings");
                    yield new Revise(summary, findings);
                }
                case "BLOCKED" -> {
                    if (findings.isEmpty()) throw malformed("BLOCKED with no findings");
                    yield new Blocked(summary, findings);
                }
                default -> throw malformed("unknown verdict '" + verdict + "'");
            };
        }

        static String label(PlanVerdict v) {
            return switch (v) {
                case Agree a -> "AGREE";
                case Revise r -> "REVISE";
                case Blocked b -> "BLOCKED";
            };
        }

        /// The exit code of a verdict: 0 AGREE, 3 REVISE, 4 BLOCKED (malformed is 5 and round limit is 6, see planRound).
        static int exitCode(PlanVerdict v) {
            return switch (v) {
                case Agree a -> 0;
                case Revise r -> 3;
                case Blocked b -> 4;
            };
        }

        static List<Finding> findingsOf(PlanVerdict v) {
            return switch (v) {
                case Agree a -> List.of();
                case Revise r -> r.findings();
                case Blocked b -> b.findings();
            };
        }

        private static MalformedVerdict malformed(String why) {
            return new MalformedVerdict(why);
        }

        private static Json.Obj object(String text) {
            try {
                if (Json.parse(text.strip()) instanceof Json.Obj whole) return whole;
            } catch (RuntimeException notOneValue) {
                // not a single JSON value: the fenced block below is the answer
            }
            var block = lastJsonFence(text);
            if (block == null) throw malformed("no JSON object in the answer, whole or in a fenced json block");
            Json parsed;
            try {
                parsed = Json.parse(block);
            } catch (RuntimeException e) {
                throw malformed("the fenced json does not parse: " + e.getMessage());
            }
            if (parsed instanceof Json.Obj o) return o;
            throw malformed("the fenced json is not an object");
        }

        private static String lastJsonFence(String text) {
            String last = null;
            StringBuilder open = null;
            for (var line : text.lines().toList()) {
                var t = line.strip();
                if (open == null) {
                    if (t.equals("```json")) open = new StringBuilder();
                } else if (t.equals("```")) {
                    last = open.toString();
                    open = null;
                } else {
                    open.append(line).append('\n');
                }
            }
            return last;
        }

        private static String field(Json.Obj obj, String key) {
            if (obj.str(key) == null) throw malformed("missing or non-string field '" + key + "'");
            return obj.str(key);
        }

        private static List<Finding> findings(Json.Obj obj) {
            if (!(obj.get("findings") instanceof Json.Arr arr)) throw malformed("field 'findings' is missing or not an array");
            var out = new ArrayList<Finding>();
            var ids = new java.util.HashSet<String>();
            for (var item : arr.items()) {
                if (!(item instanceof Json.Obj f)) throw malformed("a finding is not an object");
                var finding = new Finding(field(f, "id"), field(f, "severity"), field(f, "claim"), field(f, "evidence"),
                        field(f, "required_change"));
                if (finding.id().isBlank()) throw malformed("a finding has an empty id");
                if (!List.of("blocking", "major", "minor").contains(finding.severity())) {
                    throw malformed("finding " + finding.id() + " has unknown severity '" + finding.severity() + "'");
                }
                if (!ids.add(finding.id())) throw malformed("duplicate finding id " + finding.id());
                out.add(finding);
            }
            return List.copyOf(out);
        }
    }

    record Agree(String summary) implements PlanVerdict {}

    /// `findings` is never empty.
    record Revise(String summary, List<Finding> findings) implements PlanVerdict {}

    /// `findings` is never empty.
    record Blocked(String summary, List<Finding> findings) implements PlanVerdict {}

    record Finding(String id, String severity, String claim, String evidence, String requiredChange) {}

    /// One line of a `## Dispositions` section: `<id>: <accepted|rejected|superseded> - <reason>`.
    record Disposition(String id, String resolution, String reason) {}

    static final class MalformedVerdict extends RuntimeException {
        MalformedVerdict(String why) {
            super(why);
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
        if (!(verdict instanceof Revise) || !plan.loop()) return PlanVerdict.exitCode(verdict);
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

    // ---------------------------------------------------------------- helpers

    static final class UserError extends RuntimeException {
        UserError(String message) {
            super(message);
        }
    }

    record Flags(Map<String, String> named, List<String> positional) {
        /// Flags that take no value: their presence is the value "true".
        static final List<String> SWITCHES = List.of("no-loop", "json");

        static Flags parse(List<String> args) {
            var named = new LinkedHashMap<String, String>();
            var pos = new ArrayList<String>();
            for (int i = 0; i < args.size(); i++) {
                var a = args.get(i);
                if (a.startsWith("--") && a.length() > 2) {
                    var eq = a.indexOf('=');
                    if (eq > 0) {
                        named.put(a.substring(2, eq), a.substring(eq + 1));
                    } else if (SWITCHES.contains(a.substring(2))) {
                        named.put(a.substring(2), "true");
                    } else if (i + 1 < args.size()) {
                        named.put(a.substring(2), args.get(++i));
                    } else {
                        throw new UserError("flag " + a + " needs a value");
                    }
                } else {
                    pos.add(a);
                }
            }
            return new Flags(named, pos);
        }

        Optional<String> get(String name) {
            return Optional.ofNullable(named.get(name));
        }

        String required(String name, String hint) {
            return get(name).orElseThrow(() -> new UserError("--" + name + " is required (" + hint + ")"));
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

    // ---------------------------------------------------------------- minimal JSON

    sealed interface Json {
        record Obj(Map<String, Json> fields) implements Json {
            Json get(String k) {
                return fields.get(k);
            }

            String str(String k) {
                return fields.get(k) instanceof Str(var s) ? s : null;
            }

            double num(String k) {
                return fields.get(k) instanceof Num(var d) ? d : 0;
            }
        }

        record Arr(List<Json> items) implements Json {}

        record Str(String value) implements Json {}

        record Num(double value) implements Json {}

        record Bool(boolean value) implements Json {}

        record Null() implements Json {}

        static Json parse(String s) {
            var p = new Parser(s);
            var v = p.value();
            p.ws();
            if (p.i != s.length()) throw new IllegalArgumentException("trailing data at " + p.i);
            return v;
        }

        static String write(Object v) {
            return switch (v) {
                case null -> "null";
                case String s -> quote(s);
                case Number n -> n.toString();
                case Boolean b -> b.toString();
                case Map<?, ?> m -> m.entrySet().stream()
                        .map(e -> quote(e.getKey().toString()) + ":" + write(e.getValue()))
                        .collect(Collectors.joining(",", "{", "}"));
                case List<?> l -> l.stream().map(Json::write).collect(Collectors.joining(",", "[", "]"));
                default -> quote(v.toString());
            };
        }

        /// Compact JSON text of a parsed value, for a value that arrives as an object rather than as text.
        static String render(Json v) {
            return switch (v) {
                case Obj o -> o.fields().entrySet().stream()
                        .map(e -> quote(e.getKey()) + ":" + render(e.getValue()))
                        .collect(Collectors.joining(",", "{", "}"));
                case Arr a -> a.items().stream().map(Json::render).collect(Collectors.joining(",", "[", "]"));
                case Str s -> quote(s.value());
                case Num n -> String.valueOf(n.value());
                case Bool b -> String.valueOf(b.value());
                case Null nil -> "null";
            };
        }

        static String quote(String s) {
            var b = new StringBuilder("\"");
            for (var c : s.toCharArray()) {
                switch (c) {
                    case '"' -> b.append("\\\"");
                    case '\\' -> b.append("\\\\");
                    case '\n' -> b.append("\\n");
                    case '\r' -> b.append("\\r");
                    case '\t' -> b.append("\\t");
                    default -> {
                        if (c < 0x20) b.append("\\u%04x".formatted((int) c));
                        else b.append(c);
                    }
                }
            }
            return b.append('"').toString();
        }

        final class Parser {
            final String s;
            int i;

            Parser(String s) {
                this.s = s;
            }

            void ws() {
                while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
            }

            Json value() {
                ws();
                if (i >= s.length()) throw new IllegalArgumentException("unexpected end");
                return switch (s.charAt(i)) {
                    case '{' -> obj();
                    case '[' -> arr();
                    case '"' -> new Str(str());
                    case 't' -> lit("true", new Bool(true));
                    case 'f' -> lit("false", new Bool(false));
                    case 'n' -> lit("null", new Null());
                    default -> num();
                };
            }

            Json lit(String word, Json v) {
                if (!s.startsWith(word, i)) throw new IllegalArgumentException("bad literal at " + i);
                i += word.length();
                return v;
            }

            Obj obj() {
                var m = new LinkedHashMap<String, Json>();
                i++;
                ws();
                if (s.charAt(i) == '}') {
                    i++;
                    return new Obj(m);
                }
                while (true) {
                    ws();
                    var k = str();
                    ws();
                    expect(':');
                    m.put(k, value());
                    ws();
                    if (s.charAt(i) == ',') {
                        i++;
                        continue;
                    }
                    expect('}');
                    return new Obj(m);
                }
            }

            Arr arr() {
                var l = new ArrayList<Json>();
                i++;
                ws();
                if (s.charAt(i) == ']') {
                    i++;
                    return new Arr(l);
                }
                while (true) {
                    l.add(value());
                    ws();
                    if (s.charAt(i) == ',') {
                        i++;
                        continue;
                    }
                    expect(']');
                    return new Arr(l);
                }
            }

            String str() {
                expect('"');
                var b = new StringBuilder();
                while (true) {
                    var c = s.charAt(i++);
                    if (c == '"') return b.toString();
                    if (c != '\\') {
                        b.append(c);
                        continue;
                    }
                    var e = s.charAt(i++);
                    switch (e) {
                        case 'n' -> b.append('\n');
                        case 't' -> b.append('\t');
                        case 'r' -> b.append('\r');
                        case 'b' -> b.append('\b');
                        case 'f' -> b.append('\f');
                        case 'u' -> {
                            b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                        }
                        default -> b.append(e);
                    }
                }
            }

            Num num() {
                int st = i;
                while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
                if (st == i) throw new IllegalArgumentException("unexpected '" + s.charAt(i) + "' at " + i);
                return new Num(Double.parseDouble(s.substring(st, i)));
            }

            void expect(char c) {
                if (s.charAt(i) != c) throw new IllegalArgumentException("expected '" + c + "' at " + i);
                i++;
            }
        }
    }
}
