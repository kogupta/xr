package xr.session;

import xr.state.History;
import xr.state.TurnStatus;

import java.util.ArrayList;
import java.util.List;

/// The retry breaker of a session: three consecutive turns that never really ran trip it, and `ask`, `reply` and `recover --resume` refuse until `--reset-breaker`. Counted: an `end` with status launch-failed or harness-failed, and a lost turn that was not cancelled. Any other terminal turn (a parseable harness result of any status, a cancelled turn) breaks the streak. The count derives from the log, so it holds across xr invocations; a `breaker-reset` event discards the turns launched before it.
public final class Breaker {
    private Breaker() {}

    public static final int TRIP = 3;

    /// The turns that tripped the breaker, latest first; empty when it is not tripped.
    public static List<Turn> tripped(History h, Review r) {
        var since = h.breakerReset(r.id());
        var streak = new ArrayList<Turn>();
        for (var t : r.turns().reversed()) {
            if (since.isPresent() && t.started().isBefore(since.get())) break;
            if (!counted(t)) break;
            streak.add(t);
            if (streak.size() == TRIP) return List.copyOf(streak);
        }
        return List.of();
    }

    static boolean counted(Turn t) {
        return switch (t.phase()) {
            case LOST -> true;
            case ENDED -> t.origin() instanceof Turn.Origin.Unit && (t.end().orElseThrow().status() == TurnStatus.LAUNCH_FAILED
                    || t.end().orElseThrow().status() == TurnStatus.HARNESS_FAILED);
            default -> false;
        };
    }
}
