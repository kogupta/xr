package xr.cli;

import xr.chore.Chore;
import xr.harness.AgyModels;
import xr.harness.Claude;
import xr.harness.Omp;
import xr.harness.SessionHarness;
import xr.harness.Zcode;
import xr.ide.Ide;
import xr.ide.IntelliJ;
import xr.json.Json;
import xr.model.Effort;
import xr.model.ModelArg;
import xr.model.ModelCache;
import xr.plan.Disposition;
import xr.plan.MalformedVerdict;
import xr.plan.PlanSpec;
import xr.plan.PlanVerdict;
import xr.session.Kind;
import xr.session.Review;
import xr.session.Reviews;
import xr.session.TurnSpec;

import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static xr.cli.Args.*;
import static xr.harness.Omp.checkOmpFlags;
import static xr.ide.IntelliJ.nav;
import static xr.plan.PlanRounds.*;
import static xr.session.Runner.*;

/// The xr subcommands: each parses its flags, does its work and returns the exit code. [xr.Xr#main] dispatches to them.
public final class Commands {
    private Commands() {}

    public static final List<String> SESSION_FLAGS = List.of("model", "thinking", "project", "title", "add-dir", "max-time", "ide");

    /// The agy model for chores unless `--model` says otherwise (owner's choice, 2026-10-02).
    static final String DEFAULT_CHORE_MODEL = "gemini-3.8-flash-medium";

    public static void usage() {
        System.err.println("""
                usage:
                  xr models [--harness omp|codex|claude|zcode] [--refresh]   model list with thinking levels (omp: cached 30 days;
                                             codex: ~/.codex cache; claude: fixed; zcode: the zcode-cli catalog, cached like omp); --refresh reloads
                  xr start --model [omp:<provider/id> | codex:<id> | claude:<alias> | zcode:<provider/id>] --thinking <level> --project <abs dir>
                           [--title <t>] [--add-dir <abs dir>[,<abs dir>...]] [--max-time 45m] <brief.md | ->
                           [--ide auto|require|strict|off]  auto (default): IDE tools when the project's .mcp.json has an
                                                     idea-facade4j entry and IntelliJ is ready, else a warning;
                                                     require: fail when IntelliJ is not ready; off: no IDE tools;
                                                     strict: require, and no built-in search (omp: no bash, grep, glob;
                                                     claude: no Grep, Glob). zcode takes no ide yet: require/strict refuse,
                                                     auto runs without. codex takes no strict: its shell reads files
                  xr impl  (same flags as start; --max-time defaults to 90m)
                           an implementation session: may edit the project, never commits; a claude impl brief needs
                           a "## Build" section with the build and test command
                  xr plan --model [omp:<provider/id> | codex:<id> | claude:<alias> | zcode:<provider/id>] --thinking <level> --project <abs dir>
                           --plan <abs path of the plan file> [--title <t>] [--add-dir <abs dir>[,...]]
                           [--max-time 45m] [--ide auto|require|strict|off] <brief.md | ->
                           a read-only reviewer of the plan file. Each turn ends with a verdict: AGREE, REVISE or BLOCKED.
                           Exit: 0 AGREE, 3 REVISE, 4 BLOCKED, 5 malformed verdict, 1 run failed.
                           Loop (default): after a REVISE, `xr ask <id> @file` where "## Dispositions" has one line per open
                           finding: `F1: accepted|rejected|superseded - <reason>`
                  xr verdict-check <file>                    the verdict of a saved final answer (exit 0, 3, 4 or 5)
                  xr chore [--model [agy:]<agy model>] --project <abs git dir> [--title <t>] [--max-time 30m] <brief.md | ->
                           a mechanical chore in agy (default model gemini-3.8-flash-medium, no IDE tools); the brief
                           needs a "## Files" list (paths/globs) and a "## Acceptance" ```sh block. After every turn xr
                           checks: HEAD and branch unchanged, only listed files changed, acceptance exits 0 (exit 1 if not)
                  xr agy-models [--refresh]                  agy model list, cached 30 days; --refresh reloads it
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

    public static void models(Flags f) throws IOException, InterruptedException {
        var name = f.get("harness").orElse("omp");
        if (f.get("refresh").isPresent()) ModelCache.expire(name);
        var catalog = SessionHarness.named(name).catalog();
        if (catalog.models().isEmpty()) {
            throw new UserError("`" + name + " models` returned no models; run `"
                    + (name.equals("zcode") ? "zcode-cli doctor" : name + " login") + "`");
        }
        catalog.models().forEach(m -> IO.println(m.id() + "  thinking: " + String.join(",", m.thinking().stream().map(Effort::key).toList())));
    }

    /// A review, impl or plan session in omp, codex, claude or zcode (see [Kind]).
    public static int start(Flags f, String kindKey) throws IOException, InterruptedException {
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
        var addDirs = new ArrayList<>(f.get("add-dir").map(Args::addDirs).orElse(List.of()));
        // the reviewer must read the plan file, which often lives outside the project
        if (kind instanceof Kind.Plan p && !p.spec().path().startsWith(project) && !addDirs.contains(p.spec().path().getParent())) {
            addDirs.add(p.spec().path().getParent());
        }
        var maxTime = f.get("max-time").map(Args::maxTime).orElse(kind.defaultMaxTime());
        if (harness instanceof Omp) checkOmpFlags();
        if (harness instanceof Zcode) Zcode.checkZcodeFlags();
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
    public static int chore(Flags f) throws IOException, InterruptedException {
        var model = f.get("model").map(m -> ModelArg.parse(m).forHarness("agy")).orElse(DEFAULT_CHORE_MODEL);
        var project = projectDir(f, "absolute path of the git repo to work in");
        if (f.positional().size() != 1) {
            throw new UserError("chore takes exactly one brief file (or - for stdin)");
        }
        var kind = new Kind.Chore();
        var maxTime = f.get("max-time").map(Args::maxTime).orElse(kind.defaultMaxTime());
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

    public static void preflight(Flags f) throws IOException, InterruptedException {
        IntelliJ.preflight(Path.of(f.required("project", "absolute path of the IntelliJ project or module")));
        IO.println("ok");
    }

    /// One IdeaFacade4J tool call over stdio: handshake, tools/call, print the text result. Exit 1 if the tool reports an error. `--project` fills the call's `project_path` when the json args leave it out.
    public static int facade(Flags f) throws IOException {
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

    public static int ask(Flags f) throws IOException, InterruptedException {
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
        var maxTime = f.get("max-time").map(Args::maxTime).orElse(review.kind().defaultMaxTime());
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
                    if (agent.harness() instanceof Zcode) Zcode.checkZcodeFlags();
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

    public static void status(Flags f) throws IOException {
        var review = Reviews.find(f.positional().isEmpty() ? null : f.positional().getFirst());
        var turn = review.turns().getLast();
        var events = review.harness().parse(review.runDir(), turn.n());
        System.out.printf("%-8s %s  %s%n", review.kind().key(), review.id(), review.title());
        System.out.printf("model    %s  thinking=%s%n", review.model(), turn.thinking().map(Effort::key).orElse("-"));
        System.out.printf("project  %s%n", review.project());
        System.out.printf("session  %s%n", review.session().orElse("-"));
        System.out.printf("turn     %d  state=%s  elapsed=%ds%n", turn.n(), turn.status().key(), turn.elapsed().toSeconds());
        if (review.kind() instanceof Kind.Plan) {
            var verdicts = verdicts(review.id());
            var last = verdicts.isEmpty() ? "none" : verdicts.getLast().str("verdict");
            var open = openIds(lastValidVerdict(review.id()));
            System.out.printf("round    %d  last=%s  open=%s%n", turn.n(), last,
                    open.isEmpty() ? "-" : String.join(",", open));
        }
        if (review.kind() instanceof Kind.Agent a && a.ide() != Ide.OFF) {
            System.out.printf("nav      %s%n", navMix(events.toolCalls()));
        }
        System.out.printf("tools    %d calls%s%n", events.toolCalls().size(),
                events.toolCalls().isEmpty() ? "" : "  last: " + events.toolCalls().getLast());
        System.out.printf("log      %s%n", turn.log());
    }

    public static void result(Flags f) throws IOException {
        var review = Reviews.find(f.positional().isEmpty() ? null : f.positional().getFirst());
        if (f.get("json").isPresent()) {
            if (!(review.kind() instanceof Kind.Plan)) throw new UserError("--json prints a plan verdict; review " + review.id() + " is not a plan");
            var verdicts = verdicts(review.id());
            if (verdicts.isEmpty()) throw new UserError("review " + review.id() + " has no verdict yet");
            IO.println(Json.render(verdicts.getLast()));
            return;
        }
        var n = f.get("turn").map(Args::turnNumber).orElse(review.turns().size());
        var turn = review.turns().stream().filter(t -> t.n() == n).findFirst()
                .orElseThrow(() -> new UserError("no turn " + n + " in review " + review.id()));
        var text = review.harness().parse(review.runDir(), n).finalText();
        IO.println(text.isBlank() ? "(no assistant text; turn state=" + turn.status().key() + ")" : text);
    }

    public static void list() throws IOException {
        for (var r : Reviews.all().values()) {
            var last = r.turns().getLast();
            System.out.printf("%s  %-6s %-8s turns=%d  %s  %s%n", r.id(), r.kind().key(), last.status().key(), r.turns().size(), r.model(),
                    r.title());
        }
    }

    /// The mode asked for on the command line, else `fallback` (start defaults to auto; ask keeps the session's mode). It is stored as asked: XR_NO_IDE=1 only turns IDE tools off for this invocation (see [xr.ide.IntelliJ#nav]).
    static Ide requestedIde(Flags f, Ide fallback) {
        var asked = f.get("ide").map(Ide::parse);
        if (asked.isPresent() && asked.get() != Ide.OFF && "1".equals(System.getenv("XR_NO_IDE"))) {
            System.err.println("xr: XR_NO_IDE=1 overrides --ide " + asked.get().key() + "; running without IDE tools");
        }
        return asked.orElse(fallback);
    }

    /// `xr verdict-check <file>`: the verdict of a saved final answer, read the way `xr plan` reads one. Exit 0, 3, 4 or 5.
    public static int verdictCheck(Flags f) throws IOException {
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
}
