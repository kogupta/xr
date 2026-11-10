package xr.session;

import xr.cli.ExitCode;
import xr.cli.UserError;
import xr.state.History;
import xr.state.ReviewId;
import xr.state.StateLog;
import xr.state.TurnNo;
import xr.unit.Units;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.StandardWatchEventKinds;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.TimeUnit;

/// `xr wait`: blocks until its targets settle. A `WatchService` on the state directory (inotify on Linux) wakes it on every change to the log; a tick every [#TICK] re-checks the units of unsettled targets (recording lost turns, see [Observer]) and their turn logs (for stalls). It decides nothing itself except `lost`, so it reads the log without the lock.
public final class Waiter {
    static final Duration TICK = Duration.ofSeconds(5);

    /// The default stall window; `--stall` and XR_STALL_S change it.
    public static final Duration STALL = Runner.seconds("XR_STALL_S").orElse(Duration.ofMinutes(10));

    /// `end`: only a terminal turn settles a target, a stall is reported once on stderr. `attention` (the default): a stalled turn settles it too.
    public enum For {
        END, ATTENTION
    }

    public record Target(ReviewId id, TurnNo turn) {
        /// `<id>:<turn>`, or `<id>` for the session's latest turn now. A turn that does not exist is a usage error.
        public static Target parse(String arg, History h) {
            var colon = arg.lastIndexOf(':');
            var review = h.find(Optional.of(colon < 0 ? arg : arg.substring(0, colon)));
            var turn = colon < 0 ? review.latest().n() : xr.cli.Args.turnNumber(arg.substring(colon + 1));
            if (review.turns().stream().noneMatch(t -> t.n().equals(turn))) throw new UserError("no turn " + turn + " in " + review.id());
            return new Target(review.id(), turn);
        }

        @Override
        public String toString() {
            return id + ":" + turn;
        }
    }

    /// One target as last seen: its session and turn, whether it stalled, and its exit code once settled.
    public record View(Target target, Review review, Turn turn, boolean stalled, OptionalInt exit) {
        public boolean settled() {
            return exit.isPresent();
        }
    }

    /// Every target as the wait ended, the wait's exit code, and whether its own `--timeout` elapsed.
    public record Outcome(History history, List<View> views, int exit, boolean timedOut) {}

    private final StateLog log;
    private final Units units;
    private final PrintStream err;

    public Waiter(StateLog log, Units units, PrintStream err) {
        this.log = log;
        this.units = units;
        this.err = err;
    }

    public Outcome await(List<Target> targets, For mode, boolean all, Optional<Duration> timeout, Duration stall) throws IOException, InterruptedException {
        var deadline = timeout.map(Instant.now()::plus);
        var dir = log.file().getParent();
        Files.createDirectories(dir);
        var reported = new HashSet<Target>();
        try (var watch = FileSystems.getDefault().newWatchService()) {
            dir.register(watch, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY);
            while (true) {
                var unsettled = new HashSet<>(targets);
                Observer.sweep(log, units, (id, n) -> unsettled.contains(new Target(id, n)));
                var h = log.readQuietly();
                var views = new ArrayList<View>();
                for (var t : targets) views.add(view(h, t, mode, stall));
                for (var v : views) {
                    if (v.stalled() && mode == For.END && reported.add(v.target())) {
                        err.println("xr: " + v.target() + " has stalled: its log has not grown for " + stall.toSeconds() + "s; still waiting (--for end)");
                    }
                }
                var settled = views.stream().filter(View::settled).toList();
                if (all ? settled.size() == views.size() : !settled.isEmpty()) {
                    var exit = all ? views.stream().mapToInt(v -> v.exit().getAsInt()).filter(c -> c != 0).findFirst().orElse(0) : settled.getFirst().exit().getAsInt();
                    return new Outcome(h, views, exit, false);
                }
                var left = deadline.map(d -> Duration.between(Instant.now(), d));
                if (left.isPresent() && (left.get().isNegative() || left.get().isZero())) return new Outcome(h, views, ExitCode.WAIT_TIMEOUT.code, true);
                var pause = left.filter(l -> l.compareTo(TICK) < 0).orElse(TICK);
                var key = watch.poll(Math.max(1, pause.toMillis()), TimeUnit.MILLISECONDS);
                if (key != null) {
                    key.pollEvents();
                    key.reset();
                }
            }
        }
    }

    /// A target now: settled when its turn is terminal (or a legacy turn whose process is gone), or with `--for attention` when it stalled.
    static View view(History h, Target target, For mode, Duration stall) {
        var review = h.find(target.id());
        var turn = review.turns().stream().filter(t -> t.n().equals(target.turn())).findFirst().orElseThrow();
        if (turn.phase().terminal() || turn.legacyDead()) return new View(target, review, turn, false, OptionalInt.of(Outcomes.exitCode(h, review, turn, false)));
        var stalled = stalled(review, turn, stall);
        return new View(target, review, turn, stalled, stalled && mode == For.ATTENTION ? OptionalInt.of(Outcomes.exitCode(h, review, turn, true)) : OptionalInt.empty());
    }

    /// A running harness whose turn log and stderr have not grown for the stall window. Only harnesses that stream their log can stall; a turn past its `harness-exit` is post-processing, not stalled.
    static boolean stalled(Review review, Turn turn, Duration stall) {
        if (turn.phase() != Turn.Phase.RUNNING || turn.progress().harnessExit().isPresent() || !Outcomes.streams(review)) return false;
        var last = turn.progress().start().orElseThrow().ts();
        for (var p : List.of(turn.log(), review.runDir().resolve("turn-" + turn.n() + ".err"))) {
            try {
                if (Files.exists(p)) {
                    var m = Files.getLastModifiedTime(p).toInstant();
                    if (m.isAfter(last)) last = m;
                }
            } catch (IOException e) {
                // a file being replaced: no progress information this time
            }
        }
        return !Instant.now().isBefore(last.plus(stall));
    }
}
