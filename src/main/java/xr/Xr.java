package xr;

import xr.chore.Chore;
import xr.cli.ExitCode;
import xr.cli.Flags;
import xr.cli.UserError;
import xr.harness.*;
import xr.ide.Ide;
import xr.ide.IntelliJ;
import xr.json.Json;
import xr.markdown.Markdown;
import xr.model.Effort;
import xr.model.ModelArg;
import xr.model.ModelCache;
import xr.plan.*;
import xr.session.*;

import java.io.File;
import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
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

import static java.nio.charset.StandardCharsets.UTF_8;

/// xr: drive a single reviewer or implementation session (omp, codex or claude) from one-shot shell calls.
///
/// Every launch requires an explicit, validated model and thinking level; nothing defaults. State is an append-only event log (${XDG_STATE_HOME:-~/.local/state}/xr/reviews.jsonl) plus one omp JSON event log per turn.
public final class Xr {

    public static final Path HOME = Path.of(System.getProperty("user.home"));
    public static final Path STATE = stateHome().resolve("xr");
    public static final Path REVIEWS = STATE.resolve("reviews.jsonl");
    /// The agy model for chores unless `--model` says otherwise (owner's choice, 2026-10-02).
    static final String DEFAULT_CHORE_MODEL = "gemini-3.8-flash-medium";
    public static final Duration ACCEPTANCE_TIMEOUT = Duration.ofMinutes(10);
    /// Extra time after a turn's `--max-time` before xr kills it: omp and agy stop themselves at max-time, codex and claude have no such flag. XR_KILL_GRACE_S (tests) replaces it.
    static final Duration KILL_GRACE = Optional.ofNullable(System.getenv("XR_KILL_GRACE_S")).map(s -> Duration.ofSeconds(Long.parseLong(s)))
            .orElse(Duration.ofMinutes(2));
    static final Duration EXEC_TIMEOUT = Duration.ofMinutes(2);
    static final List<String> SESSION_FLAGS = List.of("model", "thinking", "project", "title", "add-dir", "max-time", "ide");

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            usage();
            System.exit(ExitCode.USAGE.code);
        }
        var rest = List.of(args).subList(1, args.length);
        try {
            switch (args[0]) {
                case "models" -> models(Flags.parse(rest, "harness", "refresh"));
                case "preflight" -> preflight(Flags.parse(rest, "project"));
                case "facade" -> System.exit(facade(Flags.parse(rest, "project")));
                case "start" -> System.exit(start(Flags.parse(rest, SESSION_FLAGS), "review"));
                case "impl" -> System.exit(start(Flags.parse(rest, SESSION_FLAGS), "impl"));
                case "plan" -> System.exit(start(Flags.parse(rest, SESSION_FLAGS, "plan", "no-loop", "max-rounds"), "plan"));
                case "chore" -> System.exit(chore(Flags.parse(rest, "model", "project", "title", "max-time")));
                case "agy-models" -> {
                    if (Flags.parse(rest, "refresh").get("refresh").isPresent()) ModelCache.expire("agy");
                    AgyModels.load().forEach(System.out::println);
                }
                case "ask" -> System.exit(ask(Flags.parse(rest, "thinking", "add-dir", "max-time", "ide")));
                case "status" -> status(Flags.parse(rest));
                case "result" -> result(Flags.parse(rest, "turn", "json"));
                case "list" -> {
                    Flags.parse(rest);
                    list();
                }
                case "verdict-check" -> System.exit(verdictCheck(Flags.parse(rest)));
                default -> {
                    usage();
                    System.exit(ExitCode.USAGE.code);
                }
            }
        } catch (UserError e) {
            System.err.println("xr: " + e.getMessage());
            System.exit(ExitCode.USAGE.code);
        } catch (Exception | StackOverflowError e) {
            System.err.println("xr: internal error: " + e);
            e.printStackTrace();
            System.exit(ExitCode.INTERNAL_ERROR.code);
        }
    }

    static void usage() {
        System.err.println("""
                usage:
                  xr models [--harness omp|codex|claude] [--refresh]   model list with thinking levels (omp: cached 7 days;
                                             codex: ~/.codex cache; claude: fixed); --refresh reloads the omp list
                  xr start --model [omp:<provider/id> | codex:<id> | claude:<alias>] --thinking <level> --project <abs dir>
                           [--title <t>] [--add-dir <abs dir>[,<abs dir>...]] [--max-time 45m] <brief.md | ->
                           [--ide auto|require|strict|off]  auto (default): IDE tools when the project's .mcp.json has an
                                                     idea-facade4j entry and IntelliJ is ready, else a warning;
                                                     require: fail when IntelliJ is not ready; off: no IDE tools;
                                                     strict: require, and no built-in search (omp: no bash, grep, glob;
                                                     claude: no Grep, Glob). codex takes no strict: its shell reads files
                  xr impl  (same flags as start; --max-time defaults to 90m)
                           an implementation session: may edit the project, never commits; a claude impl brief needs
                           a "## Build" section with the build and test command
                  xr plan --model [omp:<provider/id> | codex:<id> | claude:<alias>] --thinking <level> --project <abs dir>
                           --plan <abs path of the plan file> [--no-loop] [--max-rounds 5] [--title <t>] [--add-dir <abs dir>[,...]]
                           [--max-time 45m] [--ide auto|require|strict|off] <brief.md | ->
                           a read-only reviewer of the plan file. Each turn ends with a verdict: AGREE, REVISE or BLOCKED.
                           Exit: 0 AGREE, 3 REVISE, 4 BLOCKED, 5 malformed verdict, 6 REVISE at the round limit, 1 run failed.
                           Loop (default): after a REVISE, `xr ask <id> @file` where "## Dispositions" has one line per open
                           finding: `F1: accepted|rejected|superseded - <reason>`
                  xr verdict-check <file>                    the verdict of a saved final answer (exit 0, 3, 4 or 5)
                  xr chore [--model [agy:]<agy model>] --project <abs git dir> [--title <t>] [--max-time 30m] <brief.md | ->
                           a mechanical chore in agy (default model gemini-3.8-flash-medium, no IDE tools); the brief
                           needs a "## Files" list (paths/globs) and a "## Acceptance" ```sh block. After every turn xr
                           checks: HEAD and branch unchanged, only listed files changed, acceptance exits 0 (exit 1 if not)
                  xr agy-models [--refresh]                  agy model list, cached 7 days; --refresh reloads it
                  xr preflight --project <abs dir>             check IntelliJ + facade without launching a model
                  xr ask [<id>] <message | @file> [--thinking <level>] [--add-dir <abs>,...] [--max-time 45m|90m] [--ide auto|require|strict|off]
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
        if (f.get("refresh").isPresent()) ModelCache.expire(name);
        var catalog = SessionHarness.named(name).catalog();
        if (catalog.models().isEmpty()) {
            throw new UserError("`" + name + " models` returned no models; run `" + name + " login` first");
        }
        catalog.models().forEach(m -> IO.println(m.id() + "  thinking: " + String.join(",", m.thinking().stream().map(Effort::key).toList())));
    }

    /// A review, impl or plan session in omp, codex or claude (see [Kind]).
    static int start(Flags f, String kindKey) throws IOException, InterruptedException {
        var asked = ModelArg.parse(f.required("model", "pick one from `xr models`"));
        var harness = asked.harness().map(SessionHarness::named).orElse(new Omp());
        var thinking = Effort.parse(f.required("thinking", "pick a level listed for the model in `xr models`"));
        var project = projectDir(f, "absolute path of the repo to work in");
        if (f.positional().size() != 1) {
            throw new UserError("start takes exactly one brief file (or - for stdin)");
        }
        var mode = requestedIde(f, Ide.AUTO);
        Kind.Agent kind = switch (kindKey) {
            case "impl" -> new Kind.Impl(harness, mode);
            case "plan" -> new Kind.Plan(harness, mode, PlanSpec.parse(f));
            default -> new Kind.Review(harness, mode);
        };
        var addDirs = new ArrayList<>(f.get("add-dir").map(Xr::addDirs).orElse(List.of()));
        // the reviewer must read the plan file, which often lives outside the project
        if (kind instanceof Kind.Plan p && !p.spec().path().startsWith(project) && !addDirs.contains(p.spec().path().getParent())) {
            addDirs.add(p.spec().path().getParent());
        }
        var maxTime = f.get("max-time").map(Xr::maxTime).orElse(kind.defaultMaxTime());
        if (harness instanceof Omp) checkOmpFlags();
        var resolved = harness.resolve(asked.model(), thinking);
        var nav = nav(kind, project);
        var brief = readArg(f.positional().getFirst(), true);
        if (harness instanceof Claude && kind instanceof Kind.Impl) Claude.build(brief); // refuses before any model turn

        var runDir = newRunDir();
        Files.writeString(runDir.resolve("brief.md"), brief);
        var review = new Review(runDir.getFileName().toString(), kind, resolved.id(), project, addDirs,
                f.get("title").orElse(firstLine(brief)), runDir, Optional.empty(), new ArrayList<>());
        var message = kind instanceof Kind.Plan p ? "Plan file: " + p.spec().path() + "\n\n" + brief : brief;
        return runTurn(new TurnSpec.Agent(review, kind, 1, message, thinking, maxTime, nav), List.of());
    }

    /// A chore runs in agy: no IDE, no thinking flag (the agy model id carries its effort), and xr checks the result itself after every turn (see [Chore#verify]).
    static int chore(Flags f) throws IOException, InterruptedException {
        var model = f.get("model").map(m -> ModelArg.parse(m).forHarness("agy")).orElse(DEFAULT_CHORE_MODEL);
        var project = projectDir(f, "absolute path of the git repo to work in");
        if (f.positional().size() != 1) {
            throw new UserError("chore takes exactly one brief file (or - for stdin)");
        }
        var kind = new Kind.Chore();
        var maxTime = f.get("max-time").map(Xr::maxTime).orElse(kind.defaultMaxTime());
        if (!AgyModels.load().contains(model) && !(ModelCache.expire("agy") && AgyModels.load().contains(model))) {
            throw new UserError("unknown agy model '" + model + "'; valid:\n  " + String.join("\n  ", AgyModels.load()));
        }
        var brief = readArg(f.positional().getFirst(), true);
        Chore.parse(brief); // refuses a brief without Files and Acceptance before any model turn

        var runDir = newRunDir();
        Files.writeString(runDir.resolve("brief.md"), brief);
        Chore.Baseline.capture(project).save(runDir);
        var review = new Review(runDir.getFileName().toString(), kind, model, project, List.of(),
                f.get("title").orElse(firstLine(brief)), runDir, Optional.empty(), new ArrayList<>());
        return runTurn(new TurnSpec.Chore(review, 1, brief, maxTime), List.of());
    }

    static void preflight(Flags f) throws IOException, InterruptedException {
        IntelliJ.preflight(Path.of(f.required("project", "absolute path of the IntelliJ project or module")));
        IO.println("ok");
    }

    /// One IdeaFacade4J tool call over stdio: handshake, tools/call, print the text result. Exit 1 if the tool reports an error. `--project` fills the call's `project_path` when the json args leave it out.
    static int facade(Flags f) throws IOException {
        var pos = f.positional();
        if (pos.isEmpty()) {
            throw new UserError("usage: xr facade [--project <dir>] <tool> [<json args>]   (tools: xr facade tools)");
        }
        var project = f.get("project");
        var listOnly = pos.getFirst().equals("tools");
        var args = new LinkedHashMap<String, Json>();
        if (!listOnly) {
            if (!(Json.tryParse(pos.size() > 1 ? pos.get(1) : "{}").orElse(null) instanceof Json.Obj(Map<String, Json> fields))) {
                throw new UserError("json args must be a JSON object");
            }
            project.ifPresent(p -> args.put("project_path", new Json.Str(p)));
            args.putAll(fields); // project_path in the json args wins over --project
        }
        var pb = new ProcessBuilder(IntelliJ.facade().toString()).redirectError(Redirect.DISCARD);
        IntelliJ.facadeEnv(pb.environment());
        var proc = pb.start();
        try (var in = proc.inputReader(UTF_8); var out = proc.outputWriter(UTF_8)) {
            IntelliJ.handshake(out, "xr");
            var request = listOnly
                    ? Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/list")
                    : Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/call", "params", Map.of("name", pos.getFirst(), "arguments", args));
            out.write(Json.write(request) + "\n");
            out.flush();
            String line;
            while ((line = in.readLine()) != null) {
                if (!(Json.tryParse(line).orElse(null) instanceof Json.Obj m) || m.num("id") != 2) continue;
                if (m.get("error") instanceof Json.Obj e) {
                    IO.println("error: " + e.str("message"));
                    return 1;
                }
                var r = (Json.Obj) m.get("result");
                if (listOnly) {
                    ((Json.Arr) r.get("tools")).items().forEach(t -> {
                        var to = (Json.Obj) t;
                        var props = to.get("inputSchema") instanceof Json.Obj sch && sch.get("properties") instanceof Json.Obj(
                                Map<String, Json> fields
                        )
                                ? String.join(",", fields.keySet()) : "";
                        IO.println(to.str("name") + "  (" + props + ")");
                    });
                    return 0;
                }
                if (r.get("content") instanceof Json.Arr(List<Json> items)) {
                    items.forEach(p -> IO.println(((Json.Obj) p).str("text")));
                }
                return r.get("isError") instanceof Json.Bool(var b) && b ? 1 : 0;
            }
            IO.println("error: facade exited without a reply (run xr preflight --project " + project.orElse("<dir>") + ")");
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
        if (review.session().isEmpty()) {
            throw new UserError("review " + review.id() + " has no session id yet (first turn still running or failed)");
        }
        if (review.running()) {
            throw new UserError("review " + review.id() + " is still running; wait for it to finish");
        }
        var message = readArg(pos.getLast(), false);
        var n = review.turns().size() + 1;
        if (f.get("add-dir").isPresent()) {
            var dirs = new java.util.LinkedHashSet<>(review.addDirs());
            dirs.addAll(addDirs(f.get("add-dir").get()));
            review = review.withAddDirs(List.copyOf(dirs));
        }
        var maxTime = f.get("max-time").map(Xr::maxTime).orElse(review.kind().defaultMaxTime());
        switch (review.kind()) {
            case Kind.Chore c -> {
                if (f.get("thinking").isPresent()) {
                    throw new UserError("a chore has no --thinking: the agy model id carries its effort; start a new chore with another --model");
                }
                if (f.get("ide").isPresent()) throw new UserError("a chore has no --ide: it runs in agy without IDE tools");
                return runTurn(new TurnSpec.Chore(review, n, message, maxTime), List.of());
            }
            case Kind.Agent agent -> {
                var dispositions = List.<Disposition>of();
                if (agent instanceof Kind.Plan p) {
                    dispositions = planDispositions(review, p.spec(), message);
                    message = "Plan file (read it again, the planner may have changed it): " + p.spec().path() + "\n\n" + message;
                }
                Effort thinking;
                if (f.get("thinking").isPresent()) {
                    if (agent.harness() instanceof Omp) checkOmpFlags();
                    thinking = Effort.parse(f.get("thinking").get());
                    agent.harness().resolve(review.model(), thinking);
                } else {
                    var id = review.id();
                    thinking = review.turns().getLast().thinking()
                            .orElseThrow(() -> new UserError("the last turn of " + id + " has no thinking level; pass --thinking"));
                }
                var kind = agent.withIde(requestedIde(f, agent.ide()));
                review = review.withKind(kind);
                return runTurn(new TurnSpec.Agent(review, kind, n, message, thinking, maxTime, nav(kind, review.project())), dispositions);
            }
        }
    }

    static void status(Flags f) throws IOException {
        var review = Reviews.find(f.positional().isEmpty() ? null : f.positional().getFirst());
        var turn = review.turns().getLast();
        var events = review.harness().parse(review.runDir(), turn.n());
        System.out.printf("%-8s %s  %s%n", review.kind().key(), review.id(), review.title());
        System.out.printf("model    %s  thinking=%s%n", review.model(), turn.thinking().map(Effort::key).orElse("-"));
        System.out.printf("project  %s%n", review.project());
        System.out.printf("session  %s%n", review.session().orElse("-"));
        System.out.printf("turn     %d  state=%s  elapsed=%ds%n", turn.n(), turn.status().key(), turn.elapsed().toSeconds());
        if (review.kind() instanceof Kind.Plan p) {
            var verdicts = verdicts(review.id());
            var last = verdicts.isEmpty() ? "none" : verdicts.getLast().str("verdict");
            var open = openIds(lastValidVerdict(review.id()));
            System.out.printf("round    %d/%d  last=%s  open=%s%n", turn.n(), p.spec().maxRounds(), last,
                    open.isEmpty() ? "-" : String.join(",", open));
        }
        if (review.kind() instanceof Kind.Agent a && a.ide() != Ide.OFF) {
            System.out.printf("nav      %s%n", navMix(events.toolCalls()));
        }
        System.out.printf("tools    %d calls%s%n", events.toolCalls().size(),
                events.toolCalls().isEmpty() ? "" : "  last: " + events.toolCalls().getLast());
        System.out.printf("log      %s%n", turn.log());
    }

    static void result(Flags f) throws IOException {
        var review = Reviews.find(f.positional().isEmpty() ? null : f.positional().getFirst());
        if (f.get("json").isPresent()) {
            if (!(review.kind() instanceof Kind.Plan)) throw new UserError("--json prints a plan verdict; review " + review.id() + " is not a plan");
            var verdicts = verdicts(review.id());
            if (verdicts.isEmpty()) throw new UserError("review " + review.id() + " has no verdict yet");
            IO.println(Json.render(verdicts.getLast()));
            return;
        }
        var n = f.get("turn").map(Xr::turnNumber).orElse(review.turns().size());
        var turn = review.turns().stream().filter(t -> t.n() == n).findFirst()
                .orElseThrow(() -> new UserError("no turn " + n + " in review " + review.id()));
        var text = review.harness().parse(review.runDir(), n).finalText();
        IO.println(text.isBlank() ? "(no assistant text; turn state=" + turn.status().key() + ")" : text);
    }

    static void list() throws IOException {
        for (var r : Reviews.all().values()) {
            var last = r.turns().getLast();
            System.out.printf("%s  %-6s %-8s turns=%d  %s  %s%n", r.id(), r.kind().key(), last.status().key(), r.turns().size(), r.model(),
                    r.title());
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

    /// `dispositions` are the answers to the open findings of a plan round; they are recorded with the turn's start.
    static int runTurn(TurnSpec turn, List<Disposition> dispositions) throws IOException, InterruptedException {
        var review = turn.review();
        var n = turn.n();
        var runDir = review.runDir();
        var log = runDir.resolve("turn-" + n + ".jsonl");
        var harness = review.harness();
        var nav = turn instanceof TurnSpec.Agent a ? a.nav() : Ide.Nav.NONE;
        var lock = launchLock(harness.name());
        Process proc;
        String planSha = null;
        try {
            ensureNoneRunning(review);
            if (review.kind() instanceof Kind.Plan p) planSha = Chore.sha256(Files.readAllBytes(p.spec().path()));
            // Every turn's prompt is kept as a file, so the run's whole prompt history can be read or handed to another tool.
            Files.writeString(runDir.resolve("turn-" + n + "-message.md"), turn.message());
            writeRunConfig(runDir, review.project(), review.kind(), nav.ide()); // every turn gets the current nudge and overlay
            var cmd = switch (turn) {
                case TurnSpec.Agent a -> a.kind().harness().command(a);
                case TurnSpec.Chore c -> new Agy().command(c);
            };

            var pb = new ProcessBuilder(cmd)
                    .directory(review.project().toFile())
                    .redirectInput(Redirect.from(Path.of("/dev/null").toFile())) // omp reads piped stdin as the prompt otherwise
                    .redirectOutput(log.toFile())
                    .redirectError(runDir.resolve("turn-" + n + ".err").toFile());
            harness.env(pb.environment(), nav);

            if ("1".equals(System.getenv("XR_DRY_RUN"))) {
                var hold = System.getenv("XR_DRY_RUN_HOLD_MS"); // test hook: keep the launch lock while a concurrent xr call runs
                if (hold != null) Thread.sleep(Long.parseLong(hold));
                cmd.forEach(a -> IO.println("argv: " + a));
                IO.println("cwd: " + review.project());
                return 0;
            }
            proc = pb.start();
            var startEv = new LinkedHashMap<String, Object>(Map.of("ev", "start", "id", review.id(), "turn", n, "ts", Instant.now().toString(),
                    "pid", proc.pid(), "log", log.toString(), "addDirs", review.addDirs().stream().map(Path::toString).toList()));
            // With the pid's start time, a later process that reuses the pid is not taken for this turn (see Turn#status).
            proc.info().startInstant().ifPresent(t -> startEv.put("pidStart", t.toString()));
            if (turn instanceof TurnSpec.Agent a) {
                startEv.put("thinking", a.thinking().key());
                startEv.put("ide", a.kind().ide().key());
            }
            if (n == 1) {
                startEv.putAll(Map.of("model", review.model(), "project", review.project().toString(), "title", review.title(),
                        "runDir", runDir.toString(), "kind", review.kind().key(), "harness", harness.name()));
                if (review.kind() instanceof Kind.Plan p) {
                    startEv.put("plan", p.spec().path().toString());
                    startEv.put("loop", p.spec().loop());
                    startEv.put("maxRounds", p.spec().maxRounds());
                }
            }
            Reviews.append(startEv);
            if (!dispositions.isEmpty()) Reviews.append(dispositionsEvent(review.id(), n, dispositions));
        } finally {
            lock.channel().close(); // releases the launch lock
        }
        System.err.printf("xr: %s %s turn %d running (pid %d, log %s)%n", review.kind().key(), review.id(), n, proc.pid(), log);

        var limit = turn.maxTime().plus(KILL_GRACE);
        int exit;
        if (proc.waitFor(limit.toSeconds(), java.util.concurrent.TimeUnit.SECONDS)) {
            exit = proc.exitValue();
        } else {
            proc.descendants().forEach(ProcessHandle::destroyForcibly);
            proc.destroyForcibly();
            proc.waitFor();
            exit = ExitCode.TIMED_OUT.code;
            System.err.printf("xr: %s %s turn %d killed after %ds (--max-time %s plus %ds grace)%n", review.kind().key(), review.id(), n,
                    limit.toSeconds(), turn.maxTimeArg(), KILL_GRACE.toSeconds());
        }
        var events = harness.parse(runDir, n);
        var endEv = new LinkedHashMap<String, Object>(Map.of("ev", "end", "id", review.id(), "turn", n,
                "ts", Instant.now().toString(), "exit", exit));
        events.sessionId().ifPresent(s -> endEv.put("session", s));
        Reviews.append(endEv);

        System.out.printf("%s %s turn %d exit=%d tools=%d%s%n%n", review.kind().key(), review.id(), n, exit, events.toolCalls().size(),
                nav.ide() ? "  nav: " + navMix(events.toolCalls()) : "");
        var text = events.finalText();
        IO.println(text.isBlank() ? "(no assistant text; see " + runDir.resolve("turn-" + n + ".err") + ")" : text);
        return switch (review.kind()) {
            case Kind.Plan p -> planRound(review, p.spec(), n, exit, events, planSha);
            case Kind.Agent a -> exit;
            case Kind.Chore c -> {
                // The chore's own report is not trusted: xr checks the tree and runs the acceptance command itself.
                var verdict = Chore.verify(review.project(), runDir, n);
                IO.println();
                IO.println(verdict.report());
                yield exit == 0 && verdict.passed() ? ExitCode.OK.code : ExitCode.FAILED.code;
            }
        };
    }

    /// Semantic (IDE symbol graph) vs text-search calls, so drift towards grep shows up after every turn.
    static String navMix(List<String> tools) {
        // Facade tools are labelled mcp__idea_facade4j_<tool> (see toolLabel).
        long semantic = tools.stream().filter(t -> t.contains("facade4j_symbol") || t.contains("facade4j_find")).count();
        long text = tools.stream().filter(t -> t.contains("facade4j_search_text") || t.equals("grep") || t.equals("glob")).count();
        return "semantic=" + semantic + " text=" + text + (text > 2 * Math.max(1, semantic) ? "  (text-heavy)" : "");
    }

    static void writeRunConfig(Path runDir, Path project, Kind kind, boolean ide) throws IOException {
        // omp's default MCP startup window (250ms) is shorter than the facade's cold start.
        Files.writeString(runDir.resolve("overlay.yml"), "mcp:\n  startupTimeoutMs: 15000\n");
        var template = resource(kind.nudge());
        // A template marks where the IDE part goes with {{IDE}}; without IDE tools the marker is dropped.
        var ideText = ide ? resource("nudge-ide.md").stripTrailing() : "";
        var nudge = template.replace("{{IDE}}", ideText).replaceAll("\n{3,}", "\n\n").stripTrailing() + "\n";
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

    /// The mode asked for on the command line, else `fallback` (start defaults to auto; ask keeps the session's mode). It is stored as asked: XR_NO_IDE=1 only turns IDE tools off for this invocation (see [#nav]).
    static Ide requestedIde(Flags f, Ide fallback) {
        var asked = f.get("ide").map(Ide::parse);
        if (asked.isPresent() && asked.get() != Ide.OFF && "1".equals(System.getenv("XR_NO_IDE"))) {
            System.err.println("xr: XR_NO_IDE=1 overrides --ide " + asked.get().key() + "; running without IDE tools");
        }
        return asked.orElse(fallback);
    }

    /// The tools of this turn. `require` and `strict` preflight and fail if IntelliJ is not ready; `strict` also drops built-in search, which codex cannot do (its shell is how it reads files). `auto` preflights only when a .mcp.json registers idea-facade4j, and otherwise runs without IDE tools after one warning.
    static Ide.Nav nav(Kind.Agent kind, Path project) throws IOException, InterruptedException {
        var mode = kind.ide();
        if (mode == Ide.STRICT && kind.harness() instanceof Codex) {
            throw new UserError("--ide strict cannot take the shell away from codex; use --ide require");
        }
        if ("1".equals(System.getenv("XR_NO_IDE")) || mode == Ide.OFF) return Ide.Nav.NONE;
        var required = mode == Ide.REQUIRE || mode == Ide.STRICT;
        if (facadeConfig(project).isEmpty()) {
            if (required) {
                throw new UserError("--ide " + mode.key() + " needs a .mcp.json that registers idea-facade4j in " + project
                        + " or a parent up to the git top-level");
            }
            return Ide.Nav.NONE;
        }
        if (required) {
            IntelliJ.preflight(project);
            return mode == Ide.STRICT ? Ide.Nav.IDE_ONLY : Ide.Nav.IDE;
        }
        try {
            IntelliJ.preflight(project);
            return Ide.Nav.IDE;
        } catch (UserError e) {
            System.err.println("xr: --ide auto: IntelliJ not ready (" + e.getMessage().lines().findFirst().orElse("")
                    + "); running without IDE tools");
            return Ide.Nav.NONE;
        }
    }

    /// The .mcp.json in the project, or in a parent up to and including the git top-level, that registers idea-facade4j.
    public static Optional<Path> facadeConfig(Path project) throws IOException {
        for (var dir = project; dir != null; dir = dir.getParent()) {
            var mcp = dir.resolve(".mcp.json");
            if (Files.isRegularFile(mcp) && Json.tryParse(Files.readString(mcp)).orElse(null) instanceof Json.Obj o
                    && o.get("mcpServers") instanceof Json.Obj servers && servers.get("idea-facade4j") != null) {
                return Optional.of(mcp);
            }
            if (Files.exists(dir.resolve(".git"))) break;
        }
        return Optional.empty();
    }

    // ---------------------------------------------------------------- state location

    /// `$XDG_STATE_HOME`, or `~/.local/state` when it is unset or empty.
    static Path stateHome() {
        var xdg = System.getenv("XDG_STATE_HOME");
        return xdg == null || xdg.isEmpty() ? HOME.resolve(".local/state") : Path.of(xdg);
    }

    /// The xr home (tools/xr), where the wrapper lives. The wrapper sets XR_HOME; it is read here, not in a static field, so that usage() still works without it.
    public static Path home() {
        var home = System.getenv("XR_HOME");
        if (home == null || home.isEmpty()) {
            throw new UserError("XR_HOME is not set; run xr through the xr wrapper (~/.local/bin/xr, see tools/xr/README.md)");
        }
        return Path.of(home);
    }

    /// A nudge template or schema from src/main/resources/xr, which the wrapper copies onto the classpath.
    public static String resource(String name) throws IOException {
        try (var in = Xr.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("xr/" + name + " is not on the classpath; the wrapper copies src/main/resources there");
            return new String(in.readAllBytes(), UTF_8);
        }
    }

    /// `--project`: an existing absolute directory.
    static Path projectDir(Flags f, String hint) {
        var project = Path.of(f.required("project", hint));
        if (!project.isAbsolute() || !Files.isDirectory(project)) {
            throw new UserError("--project must be an existing absolute directory: " + project);
        }
        return project;
    }

    /// `--add-dir a,b`: existing absolute directories.
    static List<Path> addDirs(String value) {
        var dirs = java.util.Arrays.stream(value.split(",")).map(Path::of).toList();
        for (var d : dirs) {
            if (!d.isAbsolute() || !Files.isDirectory(d)) {
                throw new UserError("--add-dir must be existing absolute directories: " + d);
            }
        }
        return dirs;
    }

    /// `--max-time` as omp and agy take it: a number with s, m or h.
    static Duration maxTime(String value) {
        var m = java.util.regex.Pattern.compile("(\\d+)([smh])").matcher(value);
        if (!m.matches()) throw new UserError("--max-time takes a number with s, m or h (45m, 2h): " + value);
        var n = Long.parseLong(m.group(1));
        return switch (m.group(2)) {
            case "s" -> Duration.ofSeconds(n);
            case "m" -> Duration.ofMinutes(n);
            default -> Duration.ofHours(n);
        };
    }

    static int turnNumber(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new UserError("--turn takes a turn number: " + value);
        }
    }

    /// A new run directory named by the time. Two runs started in the same second (on different harnesses, which lock separately) get a numeric suffix, never the same directory.
    static Path newRunDir() throws IOException {
        var stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        var runs = STATE.resolve("runs");
        Files.createDirectories(runs);
        for (int i = 1; ; i++) {
            try {
                return Files.createDirectory(runs.resolve(i == 1 ? stamp : stamp + "-" + i));
            } catch (java.nio.file.FileAlreadyExistsException taken) {
                // the next suffix
            }
        }
    }

    /// The disposition line shape: id, resolution, and an optional " - reason" tail (checked by [#dispositions]).
    static final java.util.regex.Pattern DISPOSITION = java.util.regex.Pattern.compile("([^:\\s]+):\\s*(\\S+)(?:\\s+-\\s*(.*))?");

    /// The `## Dispositions` lines of an `ask` message, checked against the open finding ids before any turn starts.
    static List<Disposition> dispositions(String message, List<String> open) {
        var section = Markdown.section(message, "dispositions");
        if (section.isEmpty()) {
            if (open.isEmpty()) return List.of();
            throw new UserError("the message needs a \"## Dispositions\" section with one line per open finding: " + String.join(", ", open));
        }
        var out = new ArrayList<Disposition>();
        var seen = new java.util.HashSet<String>();
        for (var line : section.get().lines().stream().filter(l -> !l.isBlank()).map(String::strip).toList()) {
            var m = DISPOSITION.matcher(line.startsWith("- ") ? line.substring(2).strip() : line);
            if (!m.matches()) {
                throw new UserError("a disposition line reads `<id>: accepted|rejected|superseded - <reason>`; got: " + line);
            }
            var id = m.group(1);
            var key = m.group(2);
            var reason = m.group(3) == null ? "" : m.group(3).strip();
            var resolution = Disposition.Resolution.of(key)
                    .orElseThrow(() -> new UserError("unknown resolution '" + key + "' for " + id + "; valid: accepted, rejected, superseded"));
            if (reason.isEmpty()) throw new UserError(id + " has no reason after '" + key + " -'");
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
    static List<Disposition> planDispositions(Review review, PlanSpec plan, String message) throws IOException {
        var last = lastValidVerdict(review.id());
        var found = dispositions(message, openIds(last));
        var sha = Chore.sha256(Files.readAllBytes(plan.path()));
        if (last.isPresent() && sha.equals(last.get().str("planSha256"))
                && found.stream().anyMatch(d -> d.resolution() == Disposition.Resolution.ACCEPTED)) {
            System.err.println("xr: warning: a finding is accepted but " + plan.path() + " is unchanged since round "
                    + (int) last.get().num("turn") + "; check that the plan was revised");
        }
        return found;
    }

    /// The verdict events of one review, in order.
    static List<Json.Obj> verdicts(String id) throws IOException {
        return Reviews.events().stream().filter(ev -> "verdict".equals(ev.str("ev")) && id.equals(ev.str("id"))).toList();
    }

    /// The last verdict event that is not malformed: the round whose findings are open.
    static Optional<Json.Obj> lastValidVerdict(String id) throws IOException {
        return verdicts(id).stream().filter(ev -> !"MALFORMED".equals(ev.str("verdict"))).reduce((a, b) -> b);
    }

    /// The ids of the findings in a verdict event; none when there is no valid verdict yet.
    static List<String> openIds(Optional<Json.Obj> verdict) {
        if (verdict.isEmpty() || !(verdict.get().get("findings") instanceof Json.Arr(List<Json> items))) return List.of();
        return items.stream().map(i -> ((Json.Obj) i).str("id")).toList();
    }

    static LinkedHashMap<String, Object> findingJson(Finding f) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", f.id());
        m.put("severity", f.severity().key());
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
            m.put("resolution", d.resolution().key());
            m.put("reason", d.reason());
            return m;
        }).toList());
        return ev;
    }

    /// After a plan turn: the verdict event (malformed ones included), the loop lines, and the exit code. 1 when the harness failed, 5 malformed, 6 a REVISE at the round limit.
    static int planRound(Review review, PlanSpec plan, int n, int exit, TurnResult events, String planSha) throws IOException {
        if (exit != 0) return ExitCode.FAILED.code;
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
            IO.println("verdict: MALFORMED (" + e.getMessage() + ")");
            return ExitCode.MALFORMED.code;
        }
        ev.put("verdict", PlanVerdict.label(verdict));
        ev.put("summary", verdict.summary());
        ev.put("findings", PlanVerdict.findingsOf(verdict).stream().map(Xr::findingJson).toList());
        ev.put("planSha256", planSha);
        Reviews.append(ev);
        IO.println("verdict: " + PlanVerdict.label(verdict));
        if (!(verdict instanceof PlanVerdict.Revise) || !plan.loop()) return PlanVerdict.exitCode(verdict).code;
        var open = PlanVerdict.findingsOf(verdict).stream().map(Finding::id).toList();
        IO.println("round " + n + "/" + plan.maxRounds() + "  open: " + String.join(",", open));
        if (n >= plan.maxRounds()) {
            IO.println("round limit reached; the open findings go to the user");
            return ExitCode.ROUND_LIMIT.code;
        }
        IO.println("next: xr ask " + review.id() + " @<dispositions file>");
        return ExitCode.REVISE.code;
    }

    /// `xr verdict-check <file>`: the verdict of a saved final answer, read the way `xr plan` reads one. Exit 0, 3, 4 or 5.
    static int verdictCheck(Flags f) throws IOException {
        if (f.positional().size() != 1) throw new UserError("verdict-check takes one file");
        var path = Path.of(f.positional().getFirst());
        if (!Files.isRegularFile(path)) throw new UserError("no such file: " + path);
        try {
            var verdict = PlanVerdict.parse(Files.readString(path));
            IO.println(PlanVerdict.label(verdict) + "  " + verdict.summary());
            for (var finding : PlanVerdict.findingsOf(verdict)) {
                IO.println("  " + finding.id() + " " + finding.severity().key() + ": " + finding.claim());
            }
            return PlanVerdict.exitCode(verdict).code;
        } catch (MalformedVerdict e) {
            IO.println("MALFORMED  " + e.getMessage());
            return ExitCode.MALFORMED.code;
        }
    }

    static String readArg(String arg, boolean fileByDefault) throws IOException {
        if (arg.equals("-")) return new String(System.in.readAllBytes(), UTF_8);
        if (arg.startsWith("@")) return Files.readString(Path.of(arg.substring(1)));
        return fileByDefault ? Files.readString(Path.of(arg)) : arg;
    }

    static String firstLine(String s) {
        var line = s.strip()
                .lines()
                .findFirst()
                .orElse("review")
                .replaceFirst("^#+\\s*", "");
        return line.length() > 80 ? line.substring(0, 80) : line;
    }

    /// Stdout and stderr of a short helper command (`omp models`, `git rev-parse`, ...). Its output goes to a file, so a hung command cannot block the read past [#EXEC_TIMEOUT].
    public static String exec(List<String> cmd) throws IOException, InterruptedException {
        File devNull = Path.of("/dev/null").toFile();
        var out = Files.createTempFile("xr-exec", ".out");
        var p = new ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .redirectOutput(out.toFile())
                .redirectInput(Redirect.from(devNull))
                .start();
        try {
            if (!p.waitFor(EXEC_TIMEOUT.toSeconds(), java.util.concurrent.TimeUnit.SECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                throw new UserError("`" + String.join(" ", cmd) + "` did not finish within " + EXEC_TIMEOUT.toSeconds() + "s");
            }
            return Files.readString(out);
        } finally {
            p.destroyForcibly();
            Files.deleteIfExists(out);
        }
    }
}
