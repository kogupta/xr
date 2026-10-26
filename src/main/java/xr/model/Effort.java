package xr.model;

import xr.cli.UserError;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

/// A thinking level as the harness CLIs spell it: omp `--thinking`, codex `model_reasoning_effort`, claude `--effort`. Each model takes a subset; `xr models` lists it.
public enum Effort {
    MINIMAL, LOW, MEDIUM, HIGH, XHIGH, MAX, ULTRA;

    public String key() {
        return name().toLowerCase(Locale.ROOT);
    }

    /// The level a catalog lists; empty for a level xr does not know, so a new level in `omp models` is skipped, not fatal.
    public static Optional<Effort> of(String key) {
        return Arrays.stream(values()).filter(e -> e.key().equals(key)).findFirst();
    }

    public static Effort parse(String key) {
        return of(key).orElseThrow(() -> new UserError("unknown thinking level '" + key + "'; valid: "
                + Arrays.stream(values()).map(Effort::key).collect(Collectors.joining(","))));
    }
}
