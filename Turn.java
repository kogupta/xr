package xr;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

/// One turn of a session. `pidStart` is the start time of the turn's process (absent in old events), so a later process that reuses the pid does not count as this turn. A chore turn has no thinking level.
record Turn(int n, Instant started, State state, long pid, Optional<Instant> pidStart, Path log, Optional<Effort> thinking) {
    sealed interface State {
        record Running() implements State {}

        record Ended(Instant at, int exit) implements State {}
    }

    enum Status {
        RUNNING, DONE, FAILED, DIED;

        String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    Status status() {
        return switch (state) {
            case State.Ended(var at, var exit) -> exit == 0 ? Status.DONE : Status.FAILED;
            case State.Running() -> ProcessHandle.of(pid).filter(ProcessHandle::isAlive)
                    .filter(p -> pidStart.isEmpty() || p.info().startInstant().map(pidStart.get()::equals).orElse(true))
                    .isPresent() ? Status.RUNNING : Status.DIED;
        };
    }

    Duration elapsed() {
        return Duration.between(started, state instanceof State.Ended(var at, var exit) ? at : Instant.now());
    }

    Turn ended(Instant at, int exit) {
        return new Turn(n, started, new State.Ended(at, exit), pid, pidStart, log, thinking);
    }
}
