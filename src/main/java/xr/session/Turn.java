package xr.session;

import xr.model.Effort;
import xr.state.Event;
import xr.state.TurnNo;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/// One turn of a session, folded from its events. A turn launched as a systemd unit ([Origin.Unit]) moves through the state machine of [Progress#accept]; a legacy turn (a `start` written before units, [Origin.Legacy]) has only its pid for liveness and its `end`. A chore turn has no thinking level.
public record Turn(TurnNo n, Instant started, Origin origin, Path log, Optional<Effort> thinking, Progress progress) {
    public Turn {
        Objects.requireNonNull(n, "n");
        Objects.requireNonNull(started, "started");
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(log, "log");
        Objects.requireNonNull(thinking, "thinking");
        Objects.requireNonNull(progress, "progress");
    }

    /// How the turn was started: a legacy `start` with the pid of its process (and that process's start time, absent in old events, so a later process reusing the pid does not count), or a `launch` of a systemd unit.
    public sealed interface Origin {
        record Legacy(long pid, Optional<Instant> pidStart) implements Origin {}

        record Unit(Event.Launch launch) implements Origin {}
    }

    /// The facts recorded about a turn after its launch, at most one of each.
    public record Progress(Optional<Event.Started> start, Optional<Event.HarnessExit> harnessExit, Optional<Event.Cancel> cancel, Optional<Event.End> end,
                           Optional<Event.Lost> lost) {
        public static final Progress NONE = new Progress(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());

        /// The turn state machine: the progress after `e`, or empty when `e` does not fit (the caller skips its line). `launch` then `start`, `cancel`, `end` or `lost`; `start` then `harness-exit`, `cancel`, `end` or `lost`; `harness-exit` then `cancel`, `end` or `lost`; `cancel` (once, before a terminal event) then `harness-exit` (after a start), `end` or `lost`; `lost` then only the `end` that `xr recover --finish` appends for a turn with a `harness-exit` and no `cancel`.
        public Optional<Progress> accept(Event e) {
            var open = end.isEmpty() && lost.isEmpty();
            return switch (e) {
                case Event.Started s when open && start.isEmpty() && cancel.isEmpty() -> Optional.of(new Progress(Optional.of(s), harnessExit, cancel, end, lost));
                case Event.HarnessExit x when open && start.isPresent() && harnessExit.isEmpty() ->
                        Optional.of(new Progress(start, Optional.of(x), cancel, end, lost));
                case Event.Cancel c when open && cancel.isEmpty() -> Optional.of(new Progress(start, harnessExit, Optional.of(c), end, lost));
                case Event.End x when open && !x.recovered() -> Optional.of(new Progress(start, harnessExit, cancel, Optional.of(x), lost));
                case Event.End x when end.isEmpty() && lost.isPresent() && x.recovered() && cancel.isEmpty() && harnessExit.isPresent() ->
                        Optional.of(new Progress(start, harnessExit, cancel, Optional.of(x), lost));
                case Event.Lost l when open -> Optional.of(new Progress(start, harnessExit, cancel, end, Optional.of(l)));
                default -> Optional.empty();
            };
        }
    }

    /// Where a turn is, from its events alone. LAUNCHED, RUNNING and CANCELLING hold a slot until their unit is gone; LEGACY is a legacy turn with no end, alive while its pid is.
    public enum Phase {
        LAUNCHED, RUNNING, CANCELLING, ENDED, LOST, CANCELLED, LEGACY;

        public boolean terminal() {
            return this == ENDED || this == LOST || this == CANCELLED;
        }

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public Phase phase() {
        if (progress.end().isPresent()) return Phase.ENDED;
        if (origin instanceof Origin.Legacy) return Phase.LEGACY;
        if (progress.lost().isPresent()) return progress.cancel().isPresent() ? Phase.CANCELLED : Phase.LOST;
        if (progress.cancel().isPresent()) return Phase.CANCELLING;
        return progress.start().isPresent() ? Phase.RUNNING : Phase.LAUNCHED;
    }

    /// The status of a legacy turn as `xr list` and `xr status` printed it before turns ran as units.
    public enum Status {
        RUNNING, DONE, FAILED, DIED;

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public Status status() {
        if (progress.end().isPresent()) return progress.end().get().exit() == 0 ? Status.DONE : Status.FAILED;
        return switch (origin) {
            case Origin.Legacy l -> legacyAlive(l) ? Status.RUNNING : Status.DIED;
            case Origin.Unit u -> phase().terminal() ? Status.DIED : Status.RUNNING;
        };
    }

    /// The state `xr list`, `xr status` and receipts print: a legacy turn's status as before, else the phase, with an ended turn's end status.
    public String stateKey() {
        if (origin instanceof Origin.Legacy) return status().key();
        return phase() == Phase.ENDED ? progress.end().orElseThrow().status().key() : phase().key();
    }

    /// Whether a legacy turn's process is still the one it started.
    static boolean legacyAlive(Origin.Legacy l) {
        return ProcessHandle.of(l.pid()).filter(ProcessHandle::isAlive)
                .filter(p -> l.pidStart().isEmpty() || p.info().startInstant().map(l.pidStart().get()::equals).orElse(true))
                .isPresent();
    }

    /// A legacy turn with no end whose process is gone.
    public boolean legacyDead() {
        return phase() == Phase.LEGACY && !legacyAlive((Origin.Legacy) origin);
    }

    /// Not finished yet: launched, running or cancelling, or a legacy turn whose process is alive. This reads the log (and a legacy pid), not the unit; see [Observer] for turns whose unit is gone.
    public boolean open() {
        return switch (phase()) {
            case LAUNCHED, RUNNING, CANCELLING -> true;
            case LEGACY -> !legacyDead();
            case ENDED, LOST, CANCELLED -> false;
        };
    }

    public Optional<Event.Launch> launch() {
        return origin instanceof Origin.Unit(var l) ? Optional.of(l) : Optional.empty();
    }

    public Optional<String> unit() {
        return launch().map(Event.Launch::unit);
    }

    public Optional<Event.End> end() {
        return progress.end();
    }

    public Duration elapsed() {
        var until = progress.end().map(Event.End::ts).or(() -> progress.lost().map(Event.Lost::ts)).orElse(Instant.now());
        return Duration.between(started, until);
    }

    public Turn with(Progress p) {
        return new Turn(n, started, origin, log, thinking, p);
    }
}
