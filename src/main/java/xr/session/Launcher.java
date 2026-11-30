package xr.session;

import xr.chore.Chore;
import xr.cli.Env;
import xr.cli.UserError;
import xr.friction.FrictionKind;
import xr.harness.HarnessName;
import xr.state.Event;
import xr.state.History;
import xr.state.ReviewId;
import xr.state.SessionId;
import xr.state.StateLog;
import xr.state.TurnNo;
import xr.state.TurnStatus;
import xr.unit.Units;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/// Launches a turn as a transient systemd user unit, inside one state transaction: the idempotency key first, then lost turns are recorded, then the per-session rule, the retry breaker, the verb's own checks and the harness's slots; then the turn's spec and message files, the `launch` event (with any answer, breaker-reset or dispositions of the same decision), and `systemd-run`, whose failure appends `end` with status launch-failed. The lock is released only after `systemd-run` returns, so no observer sees a launch without its unit unless the launcher died.
public final class Launcher {
    private final StateLog log;
    private final Units units;
    private final Path configDir;

    public Launcher(StateLog log, Units units, Path configDir) {
        this.log = log;
        this.units = units;
        this.configDir = configDir;
    }

    /// The unit name prefix; XR_UNIT_PREFIX (tests) replaces `xr`.
    static String unitPrefix() {
        var p = System.getenv("XR_UNIT_PREFIX");
        return p == null || p.isBlank() ? "xr" : p;
    }

    /// The Claude Code session that runs this xr, from CLAUDE_CODE_SESSION_ID (set in its Bash tool's environment): recorded in each launch, so `xr list --json` can tell an orchestrator its own sessions.
    public static Optional<String> orchestrator() {
        return Optional.ofNullable(System.getenv("CLAUDE_CODE_SESSION_ID")).map(String::strip).filter(s -> !s.isEmpty());
    }

    public static String unitName(ReviewId id, TurnNo n) {
        return unitPrefix() + "-" + id + "-t" + n + ".service";
    }

    /// What a verb launches, decided under the lock from the history as it is then: the turn, and the events recorded before and after its `launch` in the same line.
    @FunctionalInterface
    public interface Plan {
        Prepared prepare(History h) throws IOException, InterruptedException;
    }

    public record Prepared(TurnSpec turn, List<Event> before, List<Event> after) {
        public Prepared {
            before = List.copyOf(before);
            after = List.copyOf(after);
        }
    }

    /// `session` is empty for a verb that opens a session (`start`, `impl`, `plan`, `chore`); `harness` is the harness whose slot the turn takes.
    public record Request(Optional<ReviewId> session, HarnessName harness, Optional<Event.Idem> idem, boolean resetBreaker, Plan plan) {}

    /// What a launch prints: the turn, its unit, its state and the command to run next. `replayed` when an `--idem` key named an earlier launch.
    public record Receipt(ReviewId id, TurnNo turn, String unit, String state, boolean replayed) {
        public String next() {
            return "xr wait " + id + ":" + turn;
        }

        public Map<String, Object> json() {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", id.value());
            m.put("turn", turn.value());
            m.put("unit", unit);
            m.put("state", state);
            m.put("next", next());
            if (replayed) m.put("replayed", true);
            return m;
        }
    }

    /// The receipt of the launch, or empty under XR_DRY_RUN=1, which prints the `systemd-run` argv and the harness argv and starts nothing.
    public Optional<Receipt> launch(Request req) throws IOException, InterruptedException {
        return log.transaction(tx -> {
            if (req.idem().isPresent()) {
                var replay = replay(tx.history(), req.idem().get());
                if (replay.isPresent()) return replay;
            }
            if (req.harness() == HarnessName.CC_SUBAGENT) {
                throw new UserError("a cc-subagent session is a recorded Claude Code subagent report (xr record); xr cannot run a turn of it");
            }
            Observer.sweepAll(log, units);
            var h = tx.history();
            var before = new ArrayList<Event>();
            if (req.session().isPresent()) {
                xr.state.Ownership.require(h, req.session().get());
                var review = h.find(req.session().get());
                var latest = review.latest();
                if (latest.open()) {
                    throw new UserError("turn " + latest.n() + " of " + review.id() + " is " + latest.stateKey() + "; a session runs one turn at a time (xr wait "
                            + review.id() + ":" + latest.n() + ")");
                }
                var tripped = Breaker.tripped(h, review);
                if (!tripped.isEmpty() && !req.resetBreaker()) throw new UserError(breakerMessage(review, tripped), FrictionKind.BREAKER_TRIP, review.id().value());
                if (req.resetBreaker()) before.add(new Event.BreakerReset(review.id(), Instant.now()));
            }
            var capacity = Slots.capacity(configDir, req.harness());
            var holders = Slots.holders(h, req.harness());
            if (holders.size() >= capacity) {
                throw new UserError(req.harness().key() + " has " + capacity + " slot(s), held by " + String.join(", ", holders) + "; wait for one (xr wait "
                        + String.join(" ", holders) + ") or raise " + req.harness().key() + "= in " + configDir.resolve(Slots.FILE));
            }
            var prepared = req.plan().prepare(h);
            before.addAll(prepared.before());
            return Optional.ofNullable(start(tx, prepared, before, req.idem()));
        });
    }

    /// Writes the spec and the message, appends the launch, runs `systemd-run`. Null under XR_DRY_RUN=1.
    private Receipt start(StateLog.Tx tx, Prepared prepared, List<Event> before, Optional<Event.Idem> idem) throws IOException, InterruptedException {
        var turn = prepared.turn();
        var review = turn.review();
        var n = turn.n();
        var runDir = review.runDir();
        var nav = turn instanceof TurnSpec.Agent a ? a.nav() : xr.ide.Ide.Nav.NONE;
        Runner.writeRunConfig(runDir, review.project(), review.kind(), nav.ide()); // every turn gets the current nudge and overlay
        var argv = switch (turn) {
            case TurnSpec.Agent a -> a.kind().harness().command(a);
            case TurnSpec.Chore c -> ((Kind.Chore) review.kind()).harness().command(c);
        };
        var planSha = review.kind() instanceof Kind.Plan p ? Optional.of(Chore.sha256(Files.readAllBytes(p.spec().path()))) : Optional.<String>empty();
        var newSession = turn instanceof TurnSpec.Agent a && review.session().isEmpty() ? a.newSession() : Optional.<SessionId>empty();
        var message = runDir.resolve("turn-" + n + "-message.md");
        var specPath = runDir.resolve("turn-" + n + "-spec.json");
        var postBudget = Runner.postBudget(review.kind());
        var spec = TurnFile.of(turn, message, argv, postBudget, planSha, newSession);
        var specBytes = spec.render().getBytes(StandardCharsets.UTF_8);
        var unit = unitName(review.id(), n);
        var systemdRun = systemdRunArgs(unit, review.project(), Runner.runtimeMax(turn.maxTime(), postBudget), review.id(), n);

        if ("1".equals(System.getenv("XR_DRY_RUN"))) {
            IO.println("systemd-run: " + String.join(" ", systemdRun.stream().filter(a -> !a.equals("-E") && !a.matches("[A-Za-z_][A-Za-z0-9_]*")).toList()));
            argv.forEach(a -> IO.println("argv: " + a));
            IO.println("cwd: " + review.project());
            return null;
        }
        // the files a launch references are written before it and replaced only while no launch references them
        atomicWrite(specPath, specBytes);
        Supervisor.halt("after-spec");
        atomicWrite(message, turn.message().getBytes(StandardCharsets.UTF_8));
        Supervisor.halt("after-message");
        var settings = switch (turn) {
            case TurnSpec.Agent a -> (Event.TurnSettings) new Event.TurnSettings.Agent(a.thinking(), a.kind().ide());
            case TurnSpec.Chore c -> new Event.TurnSettings.Chore();
        };
        var opening = n.isFirst()
                ? Optional.of(new Event.Opening(review.kind(), review.model(), review.project(), review.title(), runDir)) : Optional.<Event.Opening>empty();
        var launch = new Event.Launch(review.id(), n, Instant.now(), unit, specPath, Chore.sha256(specBytes), idem, newSession, settings, review.addDirs(), opening,
                orchestrator());
        var events = new ArrayList<Event>(before);
        events.add(launch);
        if (n.isFirst()) xr.state.Ownership.opening(review.id()).ifPresent(events::add);
        events.addAll(prepared.after());
        tx.append(events);
        xr.cli.Invocations.target(review.id(), n);
        Supervisor.halt("after-launch");
        var started = units.run(systemdRun);
        if (!started.ok()) {
            System.err.println("xr: systemd-run failed (exit " + started.exit() + "): " + started.output().strip());
            tx.append(new Event.End(review.id(), n, Instant.now(), started.exit(), Optional.empty(), Optional.of(TurnStatus.LAUNCH_FAILED), Optional.empty(), false));
            return new Receipt(review.id(), n, unit, TurnStatus.LAUNCH_FAILED.key(), false);
        }
        return new Receipt(review.id(), n, unit, Turn.Phase.LAUNCHED.key(), false);
    }

    /// The receipt of the earlier launch with this `--idem` key, checked under the lock before a verb validates its model, asks for IntelliJ or checks anything else that may have changed since, so a retry of a launched request gets its receipt whatever those say now. Empty without a key or for a new key; [#launch] checks again under its own lock.
    public Optional<Receipt> replay(Optional<Event.Idem> idem) throws IOException, InterruptedException {
        if (idem.isEmpty()) return Optional.empty();
        return log.transaction(tx -> replay(tx.history(), idem.get()));
    }

    /// A known key: the receipt of its launch with the turn's current state when the request is the same, a refusal when it is not. A launch whose launcher died after the reservation shows up as lost and is never relaunched by a replay.
    private Optional<Receipt> replay(History h, Event.Idem idem) throws IOException, InterruptedException {
        var found = h.launchWithKey(idem.key());
        if (found.isEmpty()) return Optional.empty();
        var l = found.get();
        xr.state.Ownership.require(h, l.id());
        if (!l.idem().orElseThrow().identity().equals(idem.identity())) {
            throw new UserError("--idem " + idem.key() + " was used for a different request (" + l.id() + " turn " + l.turn() + ")");
        }
        Observer.sweep(log, units, (id, n) -> id.equals(l.id()) && n.equals(l.turn()));
        var turn = log.readQuietly().find(l.id()).turns().stream().filter(t -> t.n().equals(l.turn())).findFirst().orElseThrow();
        return Optional.of(new Receipt(l.id(), l.turn(), l.unit(), turn.stateKey(), true));
    }

    static String breakerMessage(Review review, List<Turn> tripped) {
        var lines = new ArrayList<String>();
        lines.add("the retry breaker of " + review.id() + " is tripped: " + tripped.size() + " consecutive turns never really ran:");
        for (var t : tripped) {
            lines.add("  turn " + t.n() + " " + t.stateKey() + "  " + review.runDir().resolve("turn-" + t.n() + ".err") + "  journalctl --user -u " + t.unit().orElse("?"));
        }
        lines.add("fix the cause, then pass --reset-breaker");
        return String.join("\n", lines);
    }

    /// Variable names systemd accepts; others (bash's exported functions) are left out.
    static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /// Variables systemd sets for a unit's own processes: copying the caller's values would give the turn the caller's InvocationID and journal stream.
    static final java.util.Set<String> SYSTEMD_OWN = java.util.Set.of("INVOCATION_ID", "JOURNAL_STREAM", "SYSTEMD_EXEC_PID", "MANAGER_PID", "NOTIFY_SOCKET",
            "LISTEN_PID", "LISTEN_FDS", "LISTEN_FDNAMES", "WATCHDOG_PID", "WATCHDOG_USEC", "MAINPID", "SERVICE_RESULT", "EXIT_CODE", "EXIT_STATUS",
            "RUNTIME_DIRECTORY", "STATE_DIRECTORY", "CACHE_DIRECTORY", "LOGS_DIRECTORY", "CONFIGURATION_DIRECTORY", "CREDENTIALS_DIRECTORY", "MEMORY_PRESSURE_WATCH",
            "MEMORY_PRESSURE_WRITE", "TRIGGER_UNIT", "TRIGGER_PATH", "TRIGGER_TIMER_REALTIME_USEC", "TRIGGER_TIMER_MONOTONIC_USEC");

    /// `systemd-run` arguments: a transient user service named `unit` whose main process is `xr run-turn <id> <n>` from the same java and jar as this xr. `Type=exec` makes `systemd-run` fail when the command cannot be executed; `-E NAME` copies each variable of this environment, since a user unit does not inherit it, except those systemd sets for the unit itself ([#SYSTEMD_OWN]).
    static List<String> systemdRunArgs(String unit, Path project, java.time.Duration runtimeMax, ReviewId id, TurnNo n) {
        var args = new ArrayList<>(List.of("--user", "--unit=" + unit, "--property=Type=exec", "--property=RuntimeMaxSec=" + runtimeMax.toSeconds(),
                "--property=KillMode=control-group", "--working-directory=" + project));
        System.getenv().keySet().stream().filter(k -> ENV_NAME.matcher(k).matches() && !SYSTEMD_OWN.contains(k)).sorted().forEach(k -> args.addAll(List.of("-E", k)));
        args.addAll(List.of("--", Env.java(), "-cp", Env.classpath(), "xr.Xr", "run-turn", id.value(), String.valueOf(n.value())));
        return args;
    }

    /// Writes a temporary file in the same directory, forces it, and renames it over `target`.
    static void atomicWrite(Path target, byte[] bytes) throws IOException {
        var tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try (var ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            var buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) ch.write(buf);
            ch.force(true);
        }
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
