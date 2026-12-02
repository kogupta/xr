package xr.cli;

import xr.chore.Chore;
import xr.friction.FrictionKind;
import xr.friction.FrictionLog;
import xr.json.Json;
import xr.session.Kind;
import xr.session.Launcher;
import xr.session.Observer;
import xr.session.Outcomes;
import xr.session.PostProcess;
import xr.session.Review;
import xr.session.Reviews;
import xr.session.Supervisor;
import xr.session.Turn;
import xr.session.TurnFile;
import xr.session.TurnSpec;
import xr.session.Waiter;
import xr.state.Event;
import xr.state.History;
import xr.state.ReviewId;
import xr.state.SessionId;
import xr.state.TurnNo;
import xr.state.TurnStatus;
import xr.unit.Systemd;
import xr.unit.Units;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

import static xr.ide.IntelliJ.nav;

/// The verbs of the turn lifecycle: launching and waiting in the foreground, `reply`, `wait`, `cancel`, `recover` and the supervisor's `run-turn`.
public final class Turns {
    private Turns() {}

    static Units units() {
        return new Systemd();
    }

    static Launcher launcher() {
        return new Launcher(Reviews.LOG, units(), Reviews.CONFIG);
    }

    /// The flags every launching verb shares.
    public record Options(boolean detach, boolean json, Optional<String> idemKey, boolean resetBreaker) {
        public static Options parse(Flags f) {
            return new Options(f.get("detach").isPresent(), f.get("json").isPresent(), f.get("idem"), f.get("reset-breaker").isPresent());
        }

        /// The `--idem` reservation: the key, and the sha-256 of the request (the verb, the flags other than --idem, --detach and --json, the positional arguments, and the content of the brief, message or answer files).
        public Optional<Event.Idem> idem(String verb, Flags f, List<String> contents) {
            return idemKey.map(key -> {
                var b = new StringBuilder(verb).append('\0');
                new TreeMap<>(f.named()).forEach((k, v) -> {
                    if (!List.of("idem", "detach", "json").contains(k)) b.append(k).append('=').append(v).append('\0');
                });
                f.positional().forEach(p -> b.append(p).append('\0'));
                contents.forEach(c -> b.append(c).append('\0'));
                return new Event.Idem(key, Chore.sha256(b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            });
        }
    }

    /// Launches the turn, prints the receipt, and unless `--detach` (or a replayed `--idem` key) waits for the turn in this process and exits with its code. Killing a foreground xr does not kill the turn; `xr cancel` does.
    static int launch(Launcher.Request request, Options opts) throws IOException, InterruptedException {
        var receipt = launcher().launch(request);
        if (receipt.isEmpty()) return ExitCode.OK.code; // XR_DRY_RUN
        var r = receipt.get();
        printReceipt(r, opts);
        if (opts.detach() || r.replayed()) return ExitCode.OK.code;
        var outcome = new Waiter(Reviews.LOG, units(), System.err).await(List.of(new Waiter.Target(r.id(), r.turn())), Waiter.For.END, false, Optional.empty(),
                Waiter.STALL);
        var view = outcome.views().getFirst();
        if (opts.json()) {
            IO.println(Json.write(Outcomes.json(outcome.history(), view.review(), view.turn(), true, false)));
        } else {
            printTurn(outcome.history(), view.review(), view.turn());
        }
        return outcome.exit();
    }

    /// A retried request whose `--idem` key is known: prints the first launch's receipt and gives the exit code, before the verb checks anything else. Each launching verb calls it first, with the identity [Options#idem] computes from its arguments as typed.
    static Optional<Integer> replayed(Optional<Event.Idem> idem, Options opts) throws IOException, InterruptedException {
        var receipt = launcher().replay(idem);
        receipt.ifPresent(r -> printReceipt(r, opts));
        return receipt.map(r -> ExitCode.OK.code);
    }

    static void printReceipt(Launcher.Receipt r, Options opts) {
        Invocations.target(r.id(), r.turn());
        if (opts.json()) IO.println(Json.write(r.json()));
        else System.err.println("xr: " + r.id() + " turn " + r.turn() + " " + r.state() + (r.replayed() ? " (an earlier launch with this --idem key)" : "") + "  unit "
                + r.unit() + "  next: " + r.next());
    }

    /// What a foreground launch prints when its turn settles: a header, the final text, and the description of the outcome.
    static void printTurn(History h, Review review, Turn turn) throws IOException {
        var n = turn.n().value();
        var events = review.harness().parse(review.runDir(), n);
        var nav = review.kind() instanceof Kind.Agent a && a.ide() != xr.ide.Ide.OFF && !events.toolCalls().isEmpty() ? "  nav: " + xr.session.Runner.navMix(events.toolCalls()) : "";
        System.out.printf("%s %s turn %d %s exit=%s tools=%d%s%n%n", review.kind().key(), review.id(), n, turn.stateKey(),
                turn.end().map(e -> String.valueOf(e.exit())).orElse("-"), events.toolCalls().size(), nav);
        var text = events.finalText();
        IO.println(text.isBlank() ? "(no assistant text; see " + review.runDir().resolve("turn-" + n + ".err") + ")" : text);
        IO.println();
        var verify = review.runDir().resolve("turn-" + n + "-verify.txt");
        if (Files.isRegularFile(verify)) IO.println(Files.readString(verify).stripTrailing());
        IO.println(Outcomes.describe(h, review, turn, false, Waiter.STALL));
    }

    /// `xr ask` on a session whose latest turn asked: the answers go through `xr reply`.
    static void refuseOpenQuestions(History h, Review review) {
        var latest = review.latest();
        if (openQuestions(h, review)) {
            throw new UserError("turn " + latest.n() + " of " + review.id() + " asked questions; answer them with xr reply " + review.id() + " "
                    + String.join(" ", Outcomes.questions(review, latest).stream().map(a -> a.id() + "=<answer>").toList()));
        }
    }

    /// The latest turn ended with status question and no `answer` closed it.
    static boolean openQuestions(History h, Review review) {
        var latest = review.latest();
        return latest.origin() instanceof Turn.Origin.Unit && latest.end().map(e -> e.status() == TurnStatus.QUESTION).orElse(false)
                && h.answer(review.id(), latest.n()).isEmpty();
    }

    /// `xr reply <id> [--turn N] Q1="..." Q2=@file`: answers every open question of the session's latest turn exactly once, and launches the next turn with them in one decision. Anything else is refused before anything is written.
    public static int reply(Flags f) throws IOException, InterruptedException {
        try {
            return replyTo(f);
        } catch (UserError e) {
            throw e.as(FrictionKind.REPLY_REFUSED, f.positional().isEmpty() ? null : f.positional().getFirst());
        }
    }

    static int replyTo(Flags f) throws IOException, InterruptedException {
        var pos = f.positional();
        if (pos.size() < 2) throw new UserError("usage: xr reply <id> [--turn N] Q1=\"answer\" Q2=@file ...");
        var opts = Options.parse(f);
        var answers = new LinkedHashMap<String, String>();
        for (var arg : pos.subList(1, pos.size())) {
            var eq = arg.indexOf('=');
            if (eq <= 0) throw new UserError("an answer reads <question id>=<text> or <question id>=@file; got: " + arg);
            var qid = arg.substring(0, eq);
            var text = Args.readArg(arg.substring(eq + 1), false);
            if (answers.containsKey(qid)) throw new UserError(qid + " is answered twice");
            if (text.isBlank()) throw new UserError("the answer to " + qid + " is empty");
            answers.put(qid, text);
        }
        var idem = opts.idem("reply", f, List.copyOf(answers.values()));
        var replayed = replayed(idem, opts);
        if (replayed.isPresent()) return replayed.get();
        var found = Invocations.resolved(Reviews.history().find(Optional.of(pos.getFirst())));
        var id = found.id();
        var askedTurn = f.get("turn").map(Args::turnNumber);
        var maxTime = f.get("max-time").map(Args::maxTime);
        var navMode = found.kind() instanceof Kind.Agent a ? Optional.of(nav(a, found.project(), Optional.empty(), previousNav(found))) : Optional.<xr.ide.Ide.Nav>empty();
        return launch(new Launcher.Request(Optional.of(id), found.harness().id(), idem, opts.resetBreaker(), h -> {
            var review = h.find(id);
            var latest = review.latest();
            if (!openQuestions(h, review)) throw new UserError(review.id() + " has no open question (its latest turn " + latest.n() + " is " + latest.stateKey() + ")");
            if (askedTurn.isPresent() && !askedTurn.get().equals(latest.n())) {
                throw new UserError("--turn " + askedTurn.get() + " is stale: the open questions are turn " + latest.n() + "'s");
            }
            var asked = Outcomes.questions(review, latest);
            if (asked.isEmpty()) throw new UserError("the envelope of turn " + latest.n() + " of " + id + " is missing; its questions cannot be read");
            var ids = asked.stream().map(a -> a.id().value()).toList();
            for (var qid : answers.keySet()) {
                if (!ids.contains(qid)) throw new UserError(qid + " is not an open question of " + id + " (open: " + String.join(", ", ids) + ")");
            }
            for (var qid : ids) {
                if (!answers.containsKey(qid)) throw new UserError("no answer to " + qid + " (open: " + String.join(", ", ids) + ")");
            }
            if (review.session().isEmpty()) throw new UserError(id + " has no harness session id to resume");
            var items = asked.stream().map(a -> new Event.AnswerItem(a.id(), answers.get(a.id().value()))).toList();
            var answer = new Event.Answer(id, latest.n(), Instant.now(), items, idem);
            var message = answerMessage(id, latest.n(), items);
            var n = review.nextTurn();
            var limit = maxTime.orElse(review.kind().defaultMaxTime());
            TurnSpec turn = switch (review.kind()) {
                case Kind.Chore c -> new TurnSpec.Chore(review, n, message, limit);
                case Kind.Agent a -> new TurnSpec.Agent(review, a, n, message, thinking(review), limit, navMode.orElseThrow());
            };
            return new Launcher.Prepared(turn, List.of(answer), List.of());
        }), opts);
    }

    /// `<xr-message kind="answer" session="<id>" turn="<n>">` with one `<answer id="Q1">` element per question, XML-escaped, so the worker can tell the orchestrator's text from content.
    static String answerMessage(ReviewId id, TurnNo asked, List<Event.AnswerItem> items) {
        var b = new StringBuilder("<xr-message kind=\"answer\" session=\"" + xml(id.value()) + "\" turn=\"" + asked + "\">\n");
        for (var i : items) b.append("<answer id=\"").append(xml(i.question().value())).append("\">").append(xml(i.text())).append("</answer>\n");
        return b.append("</xr-message>\n").toString();
    }

    /// The kinds of orchestrator text that are not answers.
    enum MessageKind {
        FOLLOW_UP("follow-up"), NOTIFICATION("notification");

        final String key;

        MessageKind(String key) {
            this.key = key;
        }
    }

    /// `<xr-message kind="follow-up|notification" session="<id>" turn="<n>">` around the XML-escaped text. `turn` is the turn the message responds to, as in [#answerMessage]: the latest turn for a follow-up, the interrupted turn for a notification.
    static String framed(MessageKind kind, ReviewId id, TurnNo about, String text) {
        return "<xr-message kind=\"" + kind.key + "\" session=\"" + xml(id.value()) + "\" turn=\"" + about + "\">\n" + xml(text) + "\n</xr-message>\n";
    }

    static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /// The thinking level of a session's latest turn, for a turn that does not ask for another.
    static xr.model.Effort thinking(Review review) {
        return review.latest().thinking().orElseThrow(() -> new UserError("the last turn of " + review.id() + " has no thinking level"));
    }

    /// `xr wait <target>... [--for end|attention] [--any|--all] [--timeout 45m] [--json]`.
    public static int wait(Flags f) throws IOException, InterruptedException {
        if (f.positional().isEmpty()) throw new UserError("usage: xr wait <id>[:<turn>]... [--for end|attention] [--any|--all] [--timeout 45m] [--json]");
        if (f.get("any").isPresent() && f.get("all").isPresent()) throw new UserError("--any and --all exclude each other");
        var mode = switch (f.get("for").orElse("attention")) {
            case "end" -> Waiter.For.END;
            case "attention" -> Waiter.For.ATTENTION;
            default -> throw new UserError("--for takes end or attention");
        };
        var timeout = f.get("timeout").map(Args::maxTime);
        var stall = Waiter.STALL;
        var h = Reviews.history();
        var targets = new ArrayList<Waiter.Target>();
        for (var arg : f.positional()) {
            var target = Waiter.Target.parse(arg, h);
            Invocations.target(target.id(), target.turn());
            targets.add(target);
        }
        var outcome = new Waiter(Reviews.LOG, units(), System.err).await(targets, mode, f.get("all").isPresent(), timeout, stall);
        for (var v : outcome.views()) {
            if (f.get("json").isPresent()) {
                IO.println(Json.write(Outcomes.json(outcome.history(), v.review(), v.turn(), v.settled(), v.stalled())));
            } else if (v.settled()) {
                IO.println(Outcomes.describe(outcome.history(), v.review(), v.turn(), v.stalled(), stall));
            } else {
                IO.println("Session " + v.review().id() + " (" + v.review().title() + ") turn " + v.turn().n() + " is " + v.turn().stateKey() + ".");
            }
        }
        if (outcome.timedOut()) System.err.println("xr: --timeout " + f.get("timeout").orElseThrow() + " elapsed");
        return outcome.exit();
    }

    /// `xr cancel <id>`: records `cancel` (refused when the latest turn is already terminal), stops the unit, then reconciles. Exit 12 once cancelled; when the supervisor's `end` came first, the turn keeps that end and its exit code; exit 1 when the stop failed (the turn stays cancelling and keeps its slot; a repeated cancel retries the stop).
    public static int cancel(Flags f) throws IOException, InterruptedException {
        if (f.positional().size() != 1) throw new UserError("usage: xr cancel <id>");
        var units = units();
        var id = Invocations.resolved(Reviews.history().find(Optional.of(f.positional().getFirst()))).id();
        Observer.sweep(Reviews.LOG, units, (rid, n) -> rid.equals(id));
        var target = Reviews.LOG.transaction(tx -> {
            xr.state.Ownership.require(tx.history(), id);
            var review = tx.history().find(id);
            var t = review.latest();
            if (t.origin() instanceof Turn.Origin.Legacy) throw new UserError("turn " + t.n() + " of " + id + " started before units; xr cannot cancel it");
            if (t.phase().terminal()) throw new UserError("turn " + t.n() + " of " + id + " is already " + t.stateKey());
            if (t.progress().cancel().isEmpty()) tx.append(new Event.Cancel(id, t.n(), Instant.now()));
            return t;
        });
        var unit = target.unit().orElseThrow();
        var stop = units.stop(unit);
        if (!stop.ok() && !stop.output().contains("not loaded")) {
            System.err.println("xr: systemctl --user stop " + unit + " failed (exit " + stop.exit() + "): " + stop.output().strip());
            return ExitCode.FAILED.code;
        }
        Observer.sweep(Reviews.LOG, units, (rid, n) -> rid.equals(id));
        var h = Reviews.LOG.readQuietly();
        var review = h.find(id);
        var t = turn(review, target.n()); // a turn launched since the stop is not the one cancelled
        if (!t.phase().terminal()) {
            System.err.println("xr: " + unit + " is still stopping; turn " + t.n() + " of " + id + " stays cancelling");
            return ExitCode.FAILED.code;
        }
        IO.println(Outcomes.describe(h, review, t, false, Waiter.STALL));
        return Outcomes.exitCode(h, review, t, false);
    }

    /// `xr recover`: records `lost` for every turn whose unit is gone, deletes leftover `*.tmp` files of interrupted launches, and lists lost, cancelled and legacy dead turns with the command that continues each. `--finish <id>` and `--resume <id>` continue one.
    public static int recover(Flags f) throws IOException, InterruptedException {
        if (f.get("finish").isPresent() && f.get("resume").isPresent()) throw new UserError("--finish and --resume exclude each other");
        if (f.get("finish").isPresent()) return finish(f.get("finish").get());
        if (f.get("resume").isPresent()) return resume(f, f.get("resume").get());
        Observer.sweepAll(Reviews.LOG, units());
        var h = Reviews.history();
        // launchers write their *.tmp files under the state lock, so a file found under it is a dead launcher's
        Reviews.LOG.transaction(tx -> {
            for (var review : tx.history().reviews().values()) deleteTmp(review.runDir());
            return null;
        });
        for (var review : h.reviews().values()) {
            var t = review.latest();
            var line = switch (t.phase()) {
                case LOST -> "lost       " + (t.progress().harnessExit().isPresent() ? "xr recover --finish " + review.id() + "  or  " : "") + "xr recover --resume " + review.id();
                case CANCELLED -> "cancelled  xr recover --resume " + review.id();
                case LEGACY -> t.legacyDead() ? "died       " + review.session().map(s -> "xr ask " + review.id() + " <message>").orElse("(no session id; start a new session)") : null;
                default -> null;
            };
            if (line != null) IO.println(review.id() + ":" + t.n() + "  " + line);
        }
        return ExitCode.OK.code;
    }

    /// Deletes the `*.tmp` files of `runDir`; the caller holds the state lock.
    static void deleteTmp(java.nio.file.Path runDir) throws IOException {
        try (var files = Files.list(runDir)) {
            for (var tmp : files.filter(p -> p.getFileName().toString().endsWith(".tmp")).toList()) Files.deleteIfExists(tmp);
        } catch (java.nio.file.NoSuchFileException gone) {
            // a run directory removed by hand
        }
    }

    /// `xr recover --finish <id>`: a lost turn whose supervisor died after the harness exited gets the supervisor's post-processing with the recorded exit code, and its `end`. Without a `harness-exit` xr cannot apply the status precedence, so it refuses; it never finishes a cancelled turn.
    static int finish(String arg) throws IOException, InterruptedException {
        var units = units();
        var id = Invocations.resolved(Reviews.history().find(Optional.of(arg))).id();
        Observer.sweep(Reviews.LOG, units, (rid, n) -> rid.equals(id));
        var h = Reviews.LOG.readQuietly();
        var review = h.find(id);
        var t = review.latest();
        if (t.phase() == Turn.Phase.CANCELLED) throw new UserError("turn " + t.n() + " of " + id + " was cancelled; recover --finish does not finish a cancelled turn");
        if (t.phase() != Turn.Phase.LOST) throw new UserError("turn " + t.n() + " of " + id + " is " + t.stateKey() + ", not lost");
        var exit = t.progress().harnessExit().orElseThrow(() -> new UserError("turn " + t.n() + " of " + id
                + " has no harness-exit: its supervisor died before the harness ended, so its exit code is unknown; use xr recover --resume " + id));
        var spec = spec(t.launch().orElseThrow());
        var recorded = Reviews.LOG.transaction(tx -> {
            xr.state.Ownership.require(tx.history(), id);
            var result = PostProcess.finish(review, t.n(), spec, exit.exit(), exit.killed());
            var events = result.events(review, t.n(), true);
            var now = tx.history().find(id).latest();
            if (!now.n().equals(t.n()) || now.progress().accept(events.getLast()).isEmpty()) return false;
            tx.append(events);
            var fr = result.friction(review, Optional.of(spec.maxTime()));
            if (fr.isPresent()) FrictionLog.of(Reviews.LOG).observed(tx.history(), id, Optional.of(t.n()), fr.get().kind(), fr.get().detail());
            return true;
        });
        if (!recorded) throw new UserError("turn " + t.n() + " of " + id + " changed while it was being finished; see xr status " + id);
        var after = Reviews.LOG.readQuietly();
        var finished = turn(after.find(id), t.n()); // a turn launched since this one ended is not the one finished
        printTurn(after, after.find(id), finished);
        return Outcomes.exitCode(after, after.find(id), finished, false);
    }

    /// Turn `n` of `review`, which exists: the caller read it from the log earlier.
    static Turn turn(Review review, TurnNo n) {
        return review.turns().stream().filter(x -> x.n().equals(n)).findFirst().orElseThrow();
    }

    /// `xr recover --resume <id>`: the next turn of a session whose latest turn was lost or cancelled, through the normal launch path. A turn that started resumes the harness session with "Resume working from where you stopped."; one that never started is relaunched with its own message, in the harness session of an earlier turn or in a new conversation.
    static int resume(Flags f, String arg) throws IOException, InterruptedException {
        var opts = Options.parse(f);
        var idem = opts.idem("recover-resume", f, List.of());
        var replayed = replayed(idem, opts);
        if (replayed.isPresent()) return replayed.get();
        var units = units();
        var found = Invocations.resolved(Reviews.history().find(Optional.of(arg)));
        var id = found.id();
        Observer.sweep(Reviews.LOG, units, (rid, n) -> rid.equals(id));
        var navMode = found.kind() instanceof Kind.Agent a ? Optional.of(nav(a, found.project(), Optional.empty(), previousNav(found))) : Optional.<xr.ide.Ide.Nav>empty();
        var maxTime = f.get("max-time").map(Args::maxTime);
        return launch(new Launcher.Request(Optional.of(id), found.harness().id(), idem, opts.resetBreaker(), h -> {
            var review = h.find(id);
            var lost = review.latest();
            if (!(lost.phase() == Turn.Phase.LOST || lost.phase() == Turn.Phase.CANCELLED)) {
                throw new UserError("turn " + lost.n() + " of " + id + " is " + lost.stateKey() + "; recover --resume continues a lost or cancelled turn (use xr ask or xr reply)");
            }
            var launch = lost.launch().orElseThrow();
            var spec = spec(launch);
            var session = harnessSession(review, lost);
            var started = lost.progress().start().isPresent();
            if (started && session.isEmpty()) {
                throw new UserError("turn " + lost.n() + " of " + id + " has no harness session id to resume; relaunch the brief as a new session:\n  " + relaunch(review, spec));
            }
            // a turn that never started gets its own message again, already framed when it was a follow-up or an answer
            var message = started ? framed(MessageKind.NOTIFICATION, id, lost.n(), RESUME) : Files.readString(spec.message());
            var resumed = session.map(review::withSession).orElse(review);
            var n = review.nextTurn();
            var limit = maxTime.orElse(spec.maxTime());
            TurnSpec turn = switch (resumed.kind()) {
                case Kind.Chore c -> new TurnSpec.Chore(resumed, n, message, limit);
                case Kind.Agent a -> new TurnSpec.Agent(resumed, a, n, message, thinking(review), limit, navMode.orElseThrow(),
                        session.isEmpty() ? xr.cli.Commands.newConversation(a.harness()) : Optional.empty());
            };
            return new Launcher.Prepared(turn, List.of(), List.of());
        }), opts);
    }

    static final String RESUME = "Resume working from where you stopped.";

    /// The harness session to continue: from the `end` events, the `launch` events (claude's `--session-id`) of turns whose harness started, or the interrupted turn's own log through the harness parser. The id a launch reserved for a turn that never started names no conversation: claude never created it.
    static Optional<SessionId> harnessSession(Review review, Turn lost) throws IOException {
        if (review.session().isPresent()) return review.session();
        for (var t : review.turns().reversed()) {
            if (t.progress().start().isEmpty()) continue;
            var fromLaunch = t.launch().flatMap(Event.Launch::harnessSession);
            if (fromLaunch.isPresent()) return fromLaunch;
        }
        return review.harness().parse(review.runDir(), lost.n().value()).sessionId().map(SessionId::new);
    }

    /// The command that relaunches a session's first message as a new session.
    static String relaunch(Review review, TurnFile spec) {
        var first = review.runDir().resolve("turn-1-message.md");
        return switch (review.kind()) {
            case Kind.Chore c -> "xr chore --model " + c.harness().name() + ":" + review.model() + " --project " + review.project() + " " + review.runDir().resolve("brief.md");
            case Kind.Agent a -> "xr " + (a instanceof Kind.Plan ? "plan" : a instanceof Kind.Impl ? "impl" : "start") + " --model " + a.harness().name() + ":"
                    + review.model() + " --thinking " + spec.thinking().map(xr.model.Effort::key).orElse("<level>") + " --project " + review.project()
                    + (a instanceof Kind.Plan p ? " --plan " + p.spec().path() : "") + (a.fullAccess() ? " --access full" : "") + " " + first;
        };
    }

    /// Reads the previous turn's resolved `Ide.Nav` from its TurnFile so follow-ups keep turn-1's System One decision sticky.
    static Optional<xr.ide.Ide.Nav> previousNav(Review review) {
        return review.latest().launch().flatMap(l -> {
            try {
                return Optional.of(spec(l).nav());
            } catch (Exception e) {
                return Optional.empty();
            }
        });
    }

    /// The spec a launch names, checked against its recorded sha-256.
    static TurnFile spec(Event.Launch launch) throws IOException {
        var bytes = Files.readAllBytes(launch.spec());
        if (!Chore.sha256(bytes).equals(launch.specSha256())) throw new UserError(launch.spec() + " does not match the sha-256 its launch recorded");
        return TurnFile.parse(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
    }

    /// `xr run-turn <id> <n>`: the supervisor, as a turn's unit runs it.
    public static int runTurn(Flags f) throws IOException, InterruptedException {
        if (f.positional().size() != 2) throw new UserError("usage: xr run-turn <id> <turn> (a turn's unit runs it)");
        return Supervisor.run(Reviews.LOG, new ReviewId(f.positional().getFirst()), Args.turnNumber(f.positional().get(1)));
    }
}
