package xr.harness;

import xr.ide.Ide;
import xr.session.EventLog;
import xr.session.TurnResult;
import xr.session.TurnSpec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

// ---------------------------------------------------------------- harnesses

/// The CLI that runs a turn: omp, codex, claude or zcode for agent sessions ([SessionHarness]), agy for impl sessions and chores ([ChoreHarness]); [Fake] runs either in tests.
public sealed interface Harness permits SessionHarness, ChoreHarness {
    /// "omp" | "agy" | "codex" | "claude" | "zcode", used in state and lock file names
    String name();

    default HarnessName id() {
        return HarnessName.of(this);
    }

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

    /// turn N's tool calls and assistant messages in order, one line each (`xr tail`); omp, agy and the fake harness write the same log format
    default java.util.List<String> digest(Path runDir, int n) throws IOException {
        return EventLog.digest(runDir.resolve("turn-" + n + ".jsonl"));
    }

    /// the harness named in state or in a `--model` prefix
    static Harness named(String name) {
        return HarnessName.parse(name).harness();
    }
}
