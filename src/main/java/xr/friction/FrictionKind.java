package xr.friction;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/// What went wrong. xr records the first nine itself; `unanswered-question` is computed when the log is read ([Health]); the last three come from the Claude Code side through `xr friction add` (the xr-bridge mod).
public enum FrictionKind {
    /// a turn or a recorded subagent report ended without a valid envelope
    MALFORMED_ENVELOPE(Scope.TURN, false),
    /// a running turn's log stopped growing for the stall window
    STALLED(Scope.TURN, false),
    /// xr killed a turn at its `--max-time`
    TIMEOUT(Scope.TURN, false),
    /// a turn's unit stopped with no `end`
    LOST(Scope.TURN, false),
    /// a launch refused by the retry breaker
    BREAKER_TRIP(Scope.EVENT, false),
    /// any xr command that exited 2 (a usage error or a refusal)
    USAGE_ERROR(Scope.EVENT, false),
    /// any xr command that exited 70
    INTERNAL_ERROR(Scope.EVENT, false),
    /// `xr reply` refused
    REPLY_REFUSED(Scope.EVENT, false),
    /// a turn's questions left without `xr reply` past the threshold (read time only, never in the log)
    UNANSWERED_QUESTION(Scope.TURN, false),
    /// peer-guard denied an xr command
    GUARD_DENIAL(Scope.EVENT, true),
    /// an xr Bash command exited 2 and xr itself recorded no usage error for it (the wrapper, the build, an older xr)
    CLI_USAGE(Scope.EVENT, true),
    /// the orchestrator ran the same xr launch again within minutes
    RETRIED_LAUNCH(Scope.EVENT, true);

    /// `TURN`: one occurrence per session turn at most, so repeated observers (every `xr list`, every `xr wait` tick) record it once. `EVENT`: every occurrence counts.
    public enum Scope {
        TURN, EVENT
    }

    public final Scope scope;
    /// whether `xr friction add` takes it
    public final boolean external;

    FrictionKind(Scope scope, boolean external) {
        this.scope = scope;
        this.external = external;
    }

    public String key() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    public static Optional<FrictionKind> of(String key) {
        return Arrays.stream(values()).filter(k -> k.key().equals(key)).findFirst();
    }
}
