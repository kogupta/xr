package xr.state;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/// The `status` of an `end` event, decided once by the supervisor in this order of precedence (see [xr.session.PostProcess]): timeout; then a non-zero harness exit, harness-failed when the harness never really started, else failed; then a missing or malformed envelope; then the envelope's own status; then, for a done chore, a verification failure (failed); else done. Launch-failed is the launcher's: `systemd-run` exited non-zero.
public enum TurnStatus {
    DONE, QUESTION, BLOCKED, FAILED, MALFORMED, TIMEOUT, LAUNCH_FAILED, HARNESS_FAILED;

    public String key() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    public static Optional<TurnStatus> of(String key) {
        return Arrays.stream(values()).filter(s -> s.key().equals(key)).findFirst();
    }
}
