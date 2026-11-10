package xr.session;

import xr.ide.Ide;
import xr.model.Effort;
import xr.state.TurnNo;

import java.nio.file.Path;
import java.time.Duration;

/// What one turn runs: the session, its number, the prompt, and the limits this turn takes from the flags.
public sealed interface TurnSpec {
    Review review();

    TurnNo n();

    String message();

    Duration maxTime();

    default Path runDir() {
        return review().runDir();
    }

    /// `--max-time` as omp and agy take it.
    default String maxTimeArg() {
        return maxTime().toSeconds() + "s";
    }

    record Agent(Review review, Kind.Agent kind, TurnNo n, String message, Effort thinking, Duration maxTime, Ide.Nav nav)
            implements TurnSpec {}

    record Chore(Review review, TurnNo n, String message, Duration maxTime) implements TurnSpec {}
}
