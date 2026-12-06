package xr.cli;

import xr.chore.Chore;
import xr.envelope.Envelope;
import xr.envelope.MalformedEnvelope;
import xr.friction.FrictionKind;
import xr.friction.FrictionLog;
import xr.harness.AgyModels;
import xr.harness.Claude;
import xr.harness.Omp;
import xr.harness.SessionHarness;
import xr.harness.Zcode;
import xr.ide.Ide;
import xr.ide.IntelliJ;
import xr.json.Json;
import xr.model.Effort;
import xr.model.ModelCache;
import xr.plan.Calibration;
import xr.plan.Disposition;
import xr.plan.FindingId;
import xr.plan.Outcome;
import xr.plan.PlanSpec;
import xr.plan.PlanCheck;
import xr.session.Attention;
import xr.session.Kind;
import xr.session.Launcher;
import xr.session.Observer;
import xr.session.Review;
import xr.session.Reviews;
import xr.session.TurnSpec;
import xr.session.Waiter;
import xr.state.AgentRef;
import xr.state.Event;
import xr.state.EventCodec;
import xr.state.ReviewId;
import xr.state.SessionId;
import xr.state.TurnNo;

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
import static xr.session.Runner.navMix;
import static xr.session.Runner.newRunDir;

/// The xr subcommands: each parses its flags, does its work and returns the exit code. [xr.Xr#main] dispatches to them.
public final class Commands {
    private Commands() {}

    public static final List<String> SESSION_FLAGS = List.of("model", "thinking", "profile", "project", "title", "add-dir", "max-time", "ide", "detach", "json", "idem");

    public static void usage() {
        System.err.println(USAGE);
    }

    public static void usage(String verb) {
        var lines = new ArrayList<String>();
        boolean include = false;
        for (var line : USAGE.lines().toList()) {
            if (line.startsWith("  xr ")) include = line.startsWith("  xr " + verb + " ");
            else if (!line.startsWith("    ")) include = false;
            if (include) lines.add(line);
        }
        if (lines.isEmpty()) throw new UserError("unknown command: " + verb);
        lines.forEach(System.err::println);
        if (verb.equals("impl")) usage("start");
    }

    private static final String USAGE = """
                usage:
                  xr models [--harness omp|codex|claude|zcode|agy] [--refresh]   model list with thinking levels (omp: cached 30 days;
                                             codex: ~/.codex cache; claude: fixed; zcode/agy: CLI catalogs, cached like omp); --refresh reloads
                  xr start --model [omp:<provider/id> | codex:<id> | claude:<alias> | zcode:<provider/id>] --thinking <level> --project <abs dir>
                           [--title <t>] [--add-dir <abs dir>[,<abs dir>...]] [--max-time 45m] <brief.md | ->
                           [--ide auto|require|strict|off]  auto (default): IDE tools when the project's .mcp.json has an
                                                     idea-facade4j entry and IntelliJ is ready, else a warning;
                                                     require: fail when IntelliJ is not ready; off: no IDE tools;
                                                     strict: require, and no built-in search (omp: no bash, grep, glob;
                                                     claude: no Grep, Glob). zcode/agy take no ide yet: require/strict refuse,
                                                     auto runs without. codex takes no strict: its shell reads files
                  xr impl  (same flags as start; --max-time defaults to 90m) [--access edit|full]
                           --model [omp:<provider/id> | codex:<id> | claude:<alias> | zcode:<provider/id> | agy:<base>]
                           agy runs implementation sessions and chores; start/plan and --access full refuse agy
                           an implementation session: may edit the project, never commits; a claude impl brief needs
                           a "## Build" section with the build and test command. --access full (kept for every later turn):
                           may run any command, commit and merge into the current branch, never push, switch branches or rewrite
                           history (codex: danger-full-access; claude: all Bash, commit and merge allowed, push/reset/rebase/branch denied by exact prefix only, so git -C . push escapes;
                           omp, zcode: full tool set as before; the nudge is what forbids these). No --ide strict with it, no ## Build needed
                  xr plan --model [omp:<provider/id> | codex:<id> | claude:<alias> | zcode:<provider/id>] --thinking <level> --project <abs dir>
                           --plan <abs path of the plan file> [--title <t>] [--add-dir <abs dir>[,...]]
                           [--max-time 45m] [--ide auto|require|strict|off] <brief.md | ->
                           a read-only reviewer of the plan file. Each turn ends with a verdict: AGREE, REVISE or BLOCKED.
                           Exit: 0 AGREE, 3 REVISE, 4 BLOCKED, 5 malformed verdict, 1 run failed.
                           Loop (default): after a REVISE, `xr ask <id> @file` where "## Dispositions" has one line per open
                           finding: `F1: accepted|rejected|superseded|fix|defer|reject - <reason>`; fix names C<n> or Goal in its reason
                           Launches and plan-session asks refuse plans that fail plan-check; no skip flag.
                  xr plan-check <file> [--write]             validate a plan and print its CPM schedule (exit 0 or 2);
                                             --write replaces or appends ## Schedule without changing other sections
                  xr envelope-check <file | -> --kind plan|review|impl|chore   a saved final answer (or stdin) against the envelope rules (exit 0 or 5)
                  xr profiles [--json]                       the named model+thinking bundles of ~/.config/xr/profiles.json, with xr calib's
                                             figures for each profile's model; --profile <name> on start, impl, plan, chore and ask
                                             stands for its --model and --thinking (a typed --model or --thinking with it is an error)
                  xr record --harness cc-subagent --model <id> --thinking <level> --kind review|plan|impl --project <abs dir>
                           [--title <t>] [--plan <abs file>] [--agent <agent id>] <report | ->
                                             a Claude Code subagent's final report as a session of one ended turn (exit as wait)
                  xr template handoff|advisor|subagent [--kind review|plan|impl] [--plan <abs file>] [--title <t>]   a brief to fill in
                  xr tail [<id>] [--limit 20]               the latest turn's tool calls and messages, one line each
                  xr chore [--model [agy:]<agy model>] --project <abs git dir> [--title <t>] [--max-time 30m] <brief.md | ->
                           a mechanical chore in agy (default model gemini-3.8-flash-medium, no IDE tools); the brief
                           needs a "## Files" list (paths/globs) and a "## Acceptance" ```sh block. After every turn xr
                           checks: HEAD and branch unchanged, only listed files changed, acceptance exits 0 (exit 1 if not)
                  xr agy-models [--refresh]                  agy model list, cached 30 days; --refresh reloads it
                  xr preflight --project <abs dir>             check IntelliJ + facade without launching a model
                  xr ask [<id>] <message | @file> [--thinking <level>] [--add-dir <abs>,...] [--max-time 45m|90m] [--ide auto|require|strict|off]
                                             (--thinking changes effort for this and later turns; same model;
                                              a review stays a review, an impl session stays an impl session, a plan stays a plan);
                                             plan and review asks need a ## Dispositions line per open finding:
                                             <id>: accepted|rejected|superseded|fix|defer|reject - <reason>; fix names C<n> or Goal
                  xr reply <id> [--turn N] Q1="answer" Q2=@file   answer every open question of the latest turn; resumes the session
                  xr wait <id>[:<turn>]... [--for end|attention] [--any|--all] [--timeout 45m] [--json]
                                             block until the turns settle; exit codes as below
                  xr cancel <id>                             stop the latest turn's unit (exit 12 once cancelled)
                  xr recover [--finish <id> | --resume <id>]   record lost turns and list what to continue; --finish records the end
                                             of a turn whose supervisor died after the harness exited; --resume launches the next turn
                launching verbs (start, impl, plan, chore, ask, reply, recover --resume) run each turn as a systemd user unit and wait
                for it; --detach returns at once with a receipt, --json prints it as {id, turn, unit, state, next}, --idem <key> makes a
                retried call return the first launch's receipt; ask, reply and recover --resume take --reset-breaker.
                exit codes: 0 done (plan or review AGREE), 1 failed, 2 usage or refusal, 3 plan or review REVISE, 4 plan or review BLOCKED, 5 malformed, 10 question,
                  11 worker blocked, 12 lost or cancelled, 13 stalled, 14 wait timeout, 70 internal error, 124 max-time
                  xr status [<review-id>]
                  xr result [<review-id>] [--turn N]
                  xr list [--json [--orchestrator <claude session id>] [--owner <owner>] [--attention]]
                  xr transfer prepare|abort|finalize|release <id> --transfer <id> --owner <old> --generation <n> --to <new>
                  xr transfer adopt <id> --transfer <id> --owner unowned --generation 1 --to <owner> --lineage <id>
                                             neutral ownership: XR_OWNER on launch, XR_OWNER and XR_GENERATION on later mutations
                  xr label <review-id> --source <harness:model> F1=accept:verified F2=reject:unverified ...
                                             an agent's judgement of a plan or code review's findings; basis verified (re-checked
                                             the cited code), outcome or unverified; the reviewer's own model may not label
                  xr calib [--outcome <git repo>]            per reviewer: findings, evidence check, dispositions, independent labels,
                                             precision, labels by source; --outcome counts accepted findings whose cited lines
                                             a later commit in that repo changed
                  xr health [--days 7] [--json]              friction by fingerprint, kind and harness against the window before,
                                             the top unresolved items with an example and their sessions, and the calib reviewer table
                  xr friction add --kind guard-denial|cli-usage|retried-launch --detail <text> [--session <id>]
                                             friction seen on the Claude Code side (the xr-bridge mod)
                  xr friction resolve <fingerprint> --commit <sha> [--note <text>]   a fix: health hides the fingerprint until it recurs
                  XR_NO_IDE=1 xr start|impl|ask ...          same as --ide off (docs-only work, no IDE tools)
                  xr facade [--project <abs dir>] <tool> [<json args>]   one IdeaFacade4J call (find, symbol, diagnostics, test, ...)
                review-id defaults to the most recent review.""";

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

    /// An agent session in omp, codex, claude or zcode, or an impl session in agy (see [Kind]).
    public static int start(Flags typed, Kind.Name name) throws IOException, InterruptedException {
        var opts = Turns.Options.parse(typed);
        // a retried request gets its first receipt before any check of the model, the project or IntelliJ
        var brief = typed.positional().size() == 1 ? readArg(typed.positional().getFirst(), true) : "";
        var idem = opts.idem(name.key(), typed, List.of(brief));
        var replayed = Turns.replayed(idem, opts);
        if (replayed.isPresent()) return replayed.get();
        var f = Profiles.expand(typed, name);
        var args = SessionArgs.Start.parse(f, name);
        var kind = args.kind();
        var harness = kind.harness();
        if (harness instanceof Omp) checkOmpFlags();
        if (harness instanceof Zcode) Zcode.checkZcodeFlags();
        var resolved = harness.resolve(args.model(), args.thinking());
        var nav = nav(kind, args.project(), Optional.of(brief), Optional.empty());
        if (harness instanceof Claude && kind instanceof Kind.Impl && !kind.fullAccess()) Claude.build(brief); // refuses before any model turn
        return Turns.launch(new Launcher.Request(Optional.empty(), harness.id(), idem, false, h -> {
            var runDir = newRunDir(Reviews.STATE);
            Files.writeString(runDir.resolve("brief.md"), brief);
            var review = new Review(ReviewId.of(runDir.getFileName().toString()), kind, resolved.id(), args.project(), args.addDirs(),
                    args.title().orElse(firstLine(brief)), runDir, Optional.empty(), new ArrayList<>());
            var message = kind instanceof Kind.Plan p ? "Plan file: " + p.spec().path() + "\n\n" + brief : brief;
            return new Launcher.Prepared(new TurnSpec.Agent(review, kind, TurnNo.FIRST, message, args.thinking(), args.maxTime(), nav, newConversation(harness)),
                    List.of(), List.of());
        }), opts);
    }

    /// The conversation id xr picks for a harness that takes one on a first turn: claude's `--session-id`.
    static Optional<SessionId> newConversation(xr.harness.Harness harness) {
        return harness instanceof Claude ? Optional.of(new SessionId(UUID.randomUUID().toString())) : Optional.empty();
    }

    /// A chore runs in agy: no IDE, no thinking flag (the agy model id carries its effort), and xr checks the result itself after every turn (see [Chore#verify]).
    public static int chore(Flags typed) throws IOException, InterruptedException {
        var opts = Turns.Options.parse(typed);
        var brief = typed.positional().size() == 1 ? readArg(typed.positional().getFirst(), true) : "";
        var idem = opts.idem("chore", typed, List.of(brief));
        var replayed = Turns.replayed(idem, opts);
        if (replayed.isPresent()) return replayed.get();
        var args = SessionArgs.Chore.parse(Profiles.expand(typed, Kind.Name.CHORE));
        var model = args.model();
        if (args.harness() instanceof xr.harness.Agy && !AgyModels.load().contains(model) && !(ModelCache.expire("agy") && AgyModels.load().contains(model))) {
            throw new UserError("unknown agy model '" + model + "'; valid:\n  " + String.join("\n  ", AgyModels.load()));
        }
        Chore.parse(brief); // refuses a brief without Files and Acceptance before any model turn
        return Turns.launch(new Launcher.Request(Optional.empty(), args.harness().id(), idem, false, h -> {
            var runDir = newRunDir(Reviews.STATE);
            Files.writeString(runDir.resolve("brief.md"), brief);
            Chore.Baseline.capture(args.project()).save(runDir);
            var review = new Review(ReviewId.of(runDir.getFileName().toString()), new Kind.Chore(args.harness()), model, args.project(), List.of(),
                    args.title().orElse(firstLine(brief)), runDir, Optional.empty(), new ArrayList<>());
            return new Launcher.Prepared(new TurnSpec.Chore(review, TurnNo.FIRST, brief, args.maxTime()), List.of(), List.of());
        }), opts);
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
        var httpUrl = IntelliJ.facadeUrlEnv().orElse(IntelliJ.DEFAULT_FACADE_URL);
        try {
            var mcp = xr.ide.HttpMcp.connect(httpUrl, "IdeaFacade4J", "falling back to stdio");
            if (listOnly) {
                mcp.listTools().forEach(to -> {
                    var props = to.get("inputSchema") instanceof Json.Obj sch && sch.get("properties") instanceof Json.Obj(Map<String, Json> fields)
                            ? String.join(",", fields.keySet()) : "";
                    IO.println(to.str("name") + "  (" + props + ")");
                });
                return 0;
            }
            var rawArgs = new LinkedHashMap<String, Object>();
            args.forEach((k, v) -> rawArgs.put(k, v instanceof Json.Str(var s) ? s : v));
            var res = mcp.call(pos.getFirst(), rawArgs);
            if (!res.text().isEmpty()) IO.println(res.text());
            return res.isError() ? 1 : 0;
        } catch (UserError | InterruptedException ignored) {
            // Fall back to stdio launcher when HTTP daemon is unavailable.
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

    /// `xr ask [<id>] <message | @file>`: the next turn of a session whose latest turn is terminal. A turn that asked questions is answered with `xr reply`, not `ask`.
    public static int ask(Flags f) throws IOException, InterruptedException {
        var opts = Turns.Options.parse(f);
        // the replay comes before parsing, which checks --add-dir directories that may be gone since the first launch
        var pos = f.positional();
        var message = pos.size() == 1 || pos.size() == 2 ? readArg(pos.getLast(), false) : "";
        var idem = opts.idem("ask", f, List.of(message));
        var replayed = Turns.replayed(idem, opts);
        if (replayed.isPresent()) return replayed.get();
        var asTyped = SessionArgs.Ask.parse(f);
        var found = Invocations.resolved(Reviews.history().find(asTyped.id()));
        var args = f.get("profile").isPresent() ? SessionArgs.Ask.parse(Profiles.expandAsk(f, found)) : asTyped;
        var id = found.id();
        var turnKind = args.forKind(found.kind());
        Optional<Ide.Nav> nav = Optional.empty();
        if (turnKind instanceof SessionArgs.Ask.Turn.Agent(var kind, var askedThinking)) {
            if (askedThinking.isPresent()) {
                if (kind.harness() instanceof Omp) checkOmpFlags();
                if (kind.harness() instanceof Zcode) Zcode.checkZcodeFlags();
                kind.harness().resolve(found.model(), askedThinking.get());
            }
            Optional<Ide.Nav> inherited = args.ide().isEmpty() ? Turns.previousNav(found) : Optional.empty();
            nav = Optional.of(nav(kind, found.project(), Optional.empty(), inherited));
        }
        var navMode = nav;
        return Turns.launch(new Launcher.Request(Optional.of(id), found.harness().id(), idem, opts.resetBreaker(), h -> {
            var review = h.find(id);
            Turns.refuseOpenQuestions(h, review);
            if (review.session().isEmpty()) {
                throw new UserError("review " + id + " has no session id yet (its first turn failed before the harness reported one); see xr recover --resume " + id);
            }
            var n = review.nextTurn();
            if (!args.addDirs().isEmpty()) {
                var dirs = new java.util.LinkedHashSet<>(review.addDirs());
                dirs.addAll(args.addDirs());
                review = review.withAddDirs(List.copyOf(dirs));
            }
            var maxTime = args.maxTime().orElse(review.kind().defaultMaxTime());
            var latest = review.latest().n();
            return switch (turnKind) {
                case SessionArgs.Ask.Turn.Chore c -> new Launcher.Prepared(new TurnSpec.Chore(review, n, Turns.framed(Turns.MessageKind.FOLLOW_UP, id, latest, message), maxTime),
                        List.of(), List.of());
                case SessionArgs.Ask.Turn.Agent(var kind, var askedThinking) -> {
                    var dispositions = switch (kind) {
                        case Kind.Review r -> reviewDispositions(h, review, message);
                        case Kind.Plan p -> planDispositions(h, review, p.spec(), message);
                        case Kind.Impl i -> List.<Disposition>of();
                    };
                    var text = kind instanceof Kind.Plan p ? "Plan file (read it again, the planner may have changed it): " + p.spec().path() + "\n\n" + message : message;
                    var last = review.latest();
                    var thinking = askedThinking.orElseGet(() -> last.thinking()
                            .orElseThrow(() -> new UserError("the last turn of " + id + " has no thinking level; pass --thinking")));
                    var turn = new TurnSpec.Agent(review.withKind(kind), kind, n, Turns.framed(Turns.MessageKind.FOLLOW_UP, id, latest, text), thinking, maxTime,
                            navMode.orElseThrow());
                    yield new Launcher.Prepared(turn, List.of(), dispositions.isEmpty() ? List.of() : List.of(new Event.Dispositions(id, n, dispositions)));
                }
            };
        }), opts);
    }

    public static void status(Flags f) throws IOException {
        var history = Reviews.history();
        var review = history.find(f.positional().stream().findFirst());
        var turn = review.turns().getLast();
        Invocations.target(review.id(), turn.n());
        var events = review.harness().parse(review.runDir(), turn.n().value());
        System.out.printf("%-8s %s  %s%n", review.kind().key(), review.id(), review.title());
        System.out.printf("model    %s  thinking=%s%n", review.model(), turn.thinking().map(Effort::key).orElse("-"));
        System.out.printf("project  %s%n", review.project());
        System.out.printf("session  %s%n", review.session().map(SessionId::value).orElse("-"));
        System.out.printf("turn     %d  state=%s  elapsed=%ds%n", turn.n().value(), turn.stateKey(), turn.elapsed().toSeconds());
        if (review.kind() instanceof Kind.Plan) {
            var verdicts = history.verdicts(review.id());
            var last = verdicts.isEmpty() ? "none" : verdicts.getLast().label();
            var open = openIds(history.lastValidVerdict(review.id()));
            System.out.printf("round    %d  last=%s  open=%s%n", turn.n().value(), last,
                    open.isEmpty() ? "-" : String.join(",", open.stream().map(FindingId::value).toList()));
        }
        if (review.kind() instanceof Kind.Agent a && a.ide() != Ide.OFF) {
            System.out.printf("nav      %s%n", navMix(events.toolCalls()));
        }
        System.out.printf("tools    %d calls%s%n", events.toolCalls().size(),
                events.toolCalls().isEmpty() ? "" : "  last: " + events.toolCalls().getLast());
        turn.unit().ifPresent(u -> System.out.printf("unit     %s  (journalctl --user -u %s)%n", u, u));
        System.out.printf("log      %s%n", turn.log());
    }

    public static void result(Flags f) throws IOException {
        var history = Reviews.history();
        var review = history.find(f.positional().stream().findFirst());
        if (f.get("json").isPresent()) {
            if (!(review.kind() instanceof Kind.Plan || review.kind() instanceof Kind.Review)) {
                throw new UserError("--json prints the verdict of a plan or code review; " + review.id() + " is a " + review.kind().key());
            }
            var verdicts = history.verdicts(review.id());
            if (verdicts.isEmpty()) throw new UserError("review " + review.id() + " has no verdict yet");
            Invocations.target(review.id(), verdicts.getLast().turn());
            IO.println(EventCodec.render(verdicts.getLast()));
            return;
        }
        var n = f.get("turn").map(Args::turnNumber).orElse(review.turns().getLast().n());
        var turn = review.turns().stream().filter(t -> t.n().equals(n)).findFirst()
                .orElseThrow(() -> new UserError("no turn " + n + " in review " + review.id()));
        Invocations.target(review.id(), turn.n());
        var text = review.harness().parse(review.runDir(), n.value()).finalText();
        IO.println(text.isBlank() ? "(no assistant text; turn state=" + turn.stateKey() + ")" : text);
    }

    /// `xr list [--json [--orchestrator <claude session id>] [--attention]]`. The text form is one line per session, as before; `--json` records lost turns first (one `systemctl show` for the open turns), then prints a JSON array with each session's latest state, what it needs (`attention`: question, blocked, failed, stalled or lost) and the command to run next. `--orchestrator` keeps the sessions that Claude Code session launched, `--attention` those that need attention.
    public static void list(Flags f) throws IOException, InterruptedException {
        if (f.get("json").isEmpty()) {
            if (f.get("orchestrator").isPresent() || f.get("owner").isPresent() || f.get("attention").isPresent()) throw new UserError("--orchestrator, --owner and --attention go with --json");
            list();
            return;
        }
        Observer.sweepAll(Reviews.LOG, Turns.units());
        var h = Reviews.LOG.read();
        var now = java.time.Instant.now();
        var out = new ArrayList<Object>();
        for (var r : h.reviews().values()) {
            var m = Attention.json(h, r, Waiter.STALL, now);
            if ("stalled".equals(m.get("attention"))) {
                FrictionLog.of(Reviews.LOG).observed(h, r.id(), Optional.of(r.latest().n()), FrictionKind.STALLED, Waiter.stallDetail(r, Waiter.STALL));
            }
            if (f.get("orchestrator").isPresent() && !f.get("orchestrator").get().equals(m.get("orchestrator"))) continue;
            if (f.get("owner").isPresent() && !f.get("owner").get().equals(m.get("owner"))) continue;
            if (f.get("attention").isPresent() && m.get("attention") == null) continue;
            out.add(m);
        }
        IO.println(Json.write(out));
    }

    /// `xr tail [<id>] [--limit N]`: the last N (20) tool calls and assistant messages of the session's latest turn, one line each, read from its log by the harness's parser; for checking a running turn without reading the raw log.
    public static void tail(Flags f) throws IOException {
        if (f.positional().size() > 1) throw new UserError("usage: xr tail [<id>] [--limit N]");
        int limit;
        try {
            limit = Integer.parseInt(f.get("limit").orElse("20"));
        } catch (NumberFormatException e) {
            throw new UserError("--limit takes a number of lines: " + f.get("limit").orElseThrow());
        }
        if (limit < 1) throw new UserError("--limit takes a positive number of lines");
        var review = Reviews.history().find(f.positional().stream().findFirst());
        var turn = review.latest();
        Invocations.target(review.id(), turn.n());
        var lines = review.harness().digest(review.runDir(), turn.n().value());
        System.out.printf("%s %s turn %d %s  %d step(s)%s%n", review.kind().key(), review.id(), turn.n().value(), turn.stateKey(), lines.size(),
                lines.size() > limit ? ", the last " + limit : "");
        lines.subList(Math.max(0, lines.size() - limit), lines.size()).forEach(IO::println);
    }

    public static void list() throws IOException {
        for (var r : Reviews.all().values()) {
            var last = r.turns().getLast();
            System.out.printf("%s  %-6s %-8s turns=%d  %s  %s%n", r.id(), r.kind().key(), last.stateKey(), r.turns().size(), r.model(),
                    r.title());
        }
    }

    /// The mode asked for on the command line, else `fallback` (start defaults to auto; ask keeps the session's mode). It is stored as asked: XR_NO_IDE=1 only turns IDE tools off for this invocation (see [xr.ide.IntelliJ#nav]).
    static Ide requestedIde(Flags f, Ide fallback) {
        var asked = f.get("ide").map(Ide::parse);
        asked.ifPresent(Commands::warnIfNoIde);
        return asked.orElse(fallback);
    }

    static void warnIfNoIde(Ide asked) {
        if (asked != Ide.OFF && "1".equals(System.getenv("XR_NO_IDE"))) {
            System.err.println("xr: XR_NO_IDE=1 overrides --ide " + asked.key() + "; running without IDE tools");
        }
    }

    /// `xr label <id> --source <harness:model> F1=accept:verified F2=reject:unverified`: an agent's judgement of a review's findings, the labels `xr calib` scores reviewers by. The reviewer's own model may not label its findings.
    public static void label(Flags f) throws IOException, InterruptedException {
        if (f.positional().size() < 2) {
            throw new UserError("usage: xr label <review-id> --source <harness:model> <finding id>=accept|reject:verified|outcome|unverified ...");
        }
        var source = AgentRef.parse(f.required("source", "the labelling agent as <harness>:<model>, e.g. claude:opus"));
        Reviews.LOG.transaction(tx -> {
            var history = tx.history();
            var review = Invocations.resolved(history.find(f.positional().stream().findFirst()));
            xr.state.Ownership.require(history, review.id());
            var reviewer = history.opening(review.id()).orElseThrow().reviewer();
            Calibration.checkNotSelf(source, reviewer, review.id());
            var known = new LinkedHashSet<FindingId>();
            for (var v : history.verdicts(review.id())) v.findings().forEach(x -> known.add(x.id()));
            var items = Calibration.parseLabels(f.positional().subList(1, f.positional().size()), known);
            tx.append(new Event.Label(review.id(), java.time.Instant.now(), source, items));
            IO.println("labelled " + items.size() + " finding(s) of " + review.id());
            return review.id();
        });
    }

    /// `xr calib [--outcome <git repo>]`: per reviewer, findings, the share whose evidence checks out, the orchestrator's dispositions, independent labels and precision, then the labels per source. `--outcome` adds the outcome check for the reviews whose project is in that repo.
    public static void calib(Flags f) throws IOException, InterruptedException {
        var history = Reviews.history();
        Set<Calibration.FindingKey> changed = Set.of();
        if (f.get("outcome").isPresent()) {
            changed = Outcome.changed(Calibration.outcomeCandidates(history), Path.of(f.get("outcome").get()).toAbsolutePath().normalize());
        }
        var rows = Calibration.rows(history, changed);
        System.out.printf("%-7s %-7s %-34s %-7s %8s %9s %12s %10s %6s%n", "kind", "harness", "model", "effort", "findings", "evidence", "orch a/r/s", "indep a/r", "prec");
        rows.forEach((r, row) -> System.out.printf("%-7s %-7s %-34s %-7s %8d %9s %12s %10s %6s%n", r.kind(), r.harness(), r.model(), r.effort(), row.findings,
                row.verifiedShare().isPresent() ? String.format("%d/%d", row.verified, row.checked) : "-",
                row.accepted + "/" + row.rejected + "/" + row.superseded, row.independentAccepted + "/" + row.independentRejected,
                row.precision().isPresent() ? String.format("%.2f", row.precision().getAsDouble()) : "n<" + Calibration.MIN_LABELS));
        var bySource = new ArrayList<String>();
        rows.forEach((r, row) -> row.sources.forEach((source, t) -> bySource.add(String.format("  %-7s %-7s %-34s %-7s %-40s %d/%d  unverified=%d%s", r.kind(), r.harness(),
                r.model(), r.effort(), source, t.accepted, t.rejected, t.unverified, t.self ? "  self: not counted" : ""))));
        if (!bySource.isEmpty()) {
            IO.println("labels by source (a/r with basis verified or outcome):");
            bySource.forEach(IO::println);
        }
        IO.println("evidence: findings whose cited path:line exists and quote matches / findings with a citation (checked when recorded).");
        IO.println("orch: the orchestrator's dispositions, not independent. indep: labels with basis verified or outcome from another model,");
        IO.println("  plus accepted findings whose cited lines a later commit changed (--outcome <git repo>). Label: xr label <id> --source <harness:model> F1=accept:verified.");
    }

    public static int planCheck(Flags f) throws IOException {
        if (f.positional().size() != 1) throw new UserError("plan-check takes one file");
        var path = Path.of(f.positional().getFirst());
        if (!Files.isRegularFile(path)) throw new UserError("no such file: " + path);
        var text = Files.readString(path);
        return switch (PlanCheck.check(text)) {
            case PlanCheck.Result.Invalid(var errors) -> {
                errors.forEach(System.out::println);
                yield ExitCode.USAGE.code;
            }
            case PlanCheck.Result.Valid valid -> {
                IO.print(PlanCheck.report(valid));
                if (f.get("write").isPresent()) Files.writeString(path, PlanCheck.writeSchedule(text, valid));
                yield ExitCode.OK.code;
            }
        };
    }

    /// `xr envelope-check <file | -> --kind plan|review|impl|chore`: a saved final answer (or stdin) read with the envelope rules of that kind. Exit 0 valid, 5 malformed.
    public static int envelopeCheck(Flags f) throws IOException {
        if (f.positional().size() != 1) throw new UserError("envelope-check takes one file");
        var kindKey = f.required("kind", "plan, review, impl or chore");
        var expect = switch (Kind.Name.of(kindKey).orElseThrow(() -> new UserError("--kind takes plan, review, impl or chore; got: " + kindKey))) {
            case PLAN, REVIEW -> Envelope.Expect.VERDICT;
            case IMPL, CHORE -> Envelope.Expect.REPORT;
        };
        var arg = f.positional().getFirst();
        String text;
        if (arg.equals("-")) {
            text = new String(System.in.readAllBytes(), UTF_8);
        } else {
            var path = Path.of(arg);
            if (!Files.isRegularFile(path)) throw new UserError("no such file: " + path);
            text = Files.readString(path);
        }
        try {
            var e = Envelope.parse(text, expect);
            IO.println(e.status().key() + "  " + e.summary());
            return ExitCode.OK.code;
        } catch (MalformedEnvelope e) {
            IO.println("MALFORMED  " + e.getMessage());
            return ExitCode.MALFORMED.code;
        }
    }
}
