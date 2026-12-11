package xr.harness;

import xr.cli.UserError;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/// The harness names as `--model` prefixes, `--source` values and the event log spell them.
public enum HarnessName {
    OMP, AGY, CODEX, CLAUDE, ZCODE,
    /// the scripted test harness (`fake:<abs script.json>`), accepted on the command line only with XR_FAKE_HARNESS=1
    FAKE,
    /// a Claude Code subagent whose final report an older xr recorded; still read, xr never runs it
    CC_SUBAGENT;

    public String key() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    public static List<String> keys() {
        return Arrays.stream(values()).map(HarnessName::key).toList();
    }

    public static Optional<HarnessName> of(String key) {
        return Arrays.stream(values()).filter(h -> h.key().equals(key)).findFirst();
    }

    public static HarnessName parse(String key) {
        return of(key).orElseThrow(() -> new UserError("unknown harness '" + key + "'; valid: " + String.join(", ", keys())));
    }

    public Harness harness() {
        return switch (this) {
            case OMP -> new Omp();
            case AGY -> new Agy();
            case CODEX -> new Codex();
            case CLAUDE -> new Claude();
            case ZCODE -> new Zcode();
            case FAKE -> new Fake();
            case CC_SUBAGENT -> new CcSubagent();
        };
    }

    public static HarnessName of(Harness h) {
        return switch (h) {
            case Omp o -> OMP;
            case Agy a -> AGY;
            case Codex c -> CODEX;
            case Claude c -> CLAUDE;
            case Zcode z -> ZCODE;
            case Fake f -> FAKE;
            case CcSubagent c -> CC_SUBAGENT;
        };
    }
}
