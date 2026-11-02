package xr.harness;

import xr.cli.UserError;
import xr.ide.Ide;
import xr.session.EventLog;
import xr.session.TurnResult;
import xr.session.TurnSpec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

// ---------------------------------------------------------------- harnesses

/// The CLI that runs a turn: omp, codex, claude or zcode for agent sessions ([SessionHarness]), agy for chores.
public sealed interface Harness permits SessionHarness, Agy {
    /// The harness names as `--model` prefixes and state take them.
    List<String> NAMES = List.of("omp", "agy", "codex", "claude", "zcode");

    /// "omp" | "agy" | "codex" | "claude" | "zcode", used in state and lock file names
    String name();

    /// mutates the ProcessBuilder env
    void env(Map<String, String> env, Ide.Nav nav);

    /// mutates the ProcessBuilder env with access to the turn, so a harness can point at
    /// per-run files in the run directory (zcode's personal-config snapshot)
    default void env(Map<String, String> env, Ide.Nav nav, TurnSpec turn) {
        env(env, nav);
    }

    /// the session id, final text and tool calls of turn N, read from turn-N.jsonl
    default TurnResult parse(Path runDir, int n) throws IOException {
        return EventLog.read(runDir.resolve("turn-" + n + ".jsonl"));
    }

    /// the harness named in state or in a `--model` prefix
    static Harness named(String name) {
        return switch (name) {
            case "omp" -> new Omp();
            case "agy" -> new Agy();
            case "codex" -> new Codex();
            case "claude" -> new Claude();
            case "zcode" -> new Zcode();
            default -> throw new UserError("unknown harness '" + name + "'; valid: " + String.join(", ", NAMES));
        };
    }
}
