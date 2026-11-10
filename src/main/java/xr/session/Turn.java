package xr.session;

import xr.model.Effort;
import xr.state.TurnNo;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

/// One turn of a session. `pidStart` is the start time of the turn's process (absent in old events), so a later process that reuses the pid does not count as this turn. A chore turn has no thinking level.
public record Turn(TurnNo n, Instant started, State state, long pid, Optional<Instant> pidStart, Path log, Optional<Effort> thinking) {
    public sealed interface State {
        record Running() implements State {}

        record Ended(Instant at, int exit) implements State {}
    }

    public enum Status {
        RUNNING, DONE, FAILED, DIED;

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public Status status() {
        return switch (state) {
            case State.Ended(var at, var exit) -> exit == 0 ? Status.DONE : Status.FAILED;
            case State.Running() -> ProcessHandle.of(pid).filter(ProcessHandle::isAlive)
                    .filter(p -> pidStart.isEmpty() || p.info().startInstant().map(pidStart.get()::equals).orElse(true))
                    .isPresent() ? Status.RUNNING : Status.DIED;
        };
    }

    public Duration elapsed() {
        return Duration.between(started, state instanceof State.Ended(var at, var exit) ? at : Instant.now());
    }

    public Turn ended(Instant at, int exit) {
        return new Turn(n, started, new State.Ended(at, exit), pid, pidStart, log, thinking);
    }
}
