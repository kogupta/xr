package xr;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

// ---------------------------------------------------------------- harnesses

/// The CLI that runs a turn: omp, codex or claude for reviews and impl sessions, agy for chores.
sealed interface Harness permits Omp, Agy, Codex, Claude {
    /// "omp" | "agy" | "codex" | "claude", used in state and lock file names
    String name();

    /// argv for one turn; `ide` says whether this turn gets IDE tools
    List<String> command(Review review, int n, Path runDir, String message, String thinking, String maxTime, boolean ide)
            throws IOException;

    /// mutates the ProcessBuilder env
    void env(Map<String, String> env, boolean ide);

    /// the session id, final text and tool calls of turn N, read from turn-N.jsonl
    default TurnResult parse(Path runDir, int n) throws IOException {
        return EventLog.read(runDir.resolve("turn-" + n + ".jsonl"));
    }

    /// the models this harness runs, with the thinking levels each accepts
    ModelCatalog catalog() throws IOException, InterruptedException;

    /// The model a launch asks for, checked against [#catalog]. A miss on a cached catalog reloads it once, so a model released since the last refresh resolves.
    default Model resolve(String model, Effort thinking) throws IOException, InterruptedException {
        try {
            return catalog().resolve(model, thinking);
        } catch (UserError miss) {
            if (!ModelCache.expire(name())) throw miss;
            return catalog().resolve(model, thinking);
        }
    }

    /// whether `--ide` can give a turn IDE tools
    boolean supportsIde();

    /// the harness named in state or in a `--model` prefix
    static Harness named(String name) {
        return switch (name) {
            case "omp" -> new Omp();
            case "agy" -> new Agy();
            case "codex" -> new Codex();
            case "claude" -> new Claude();
            default -> throw new UserError("unknown harness '" + name + "'; valid: omp, agy, codex, claude");
        };
    }
}
