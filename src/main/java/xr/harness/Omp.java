package xr.harness;

import xr.cli.UserError;
import xr.ide.Ide;
import xr.ide.IntelliJ;
import xr.model.ModelCatalog;
import xr.session.TurnSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static xr.process.Processes.exec;

/// omp in print mode with JSON events. Its IDE tools come from the project's .mcp.json; with `--ide strict` the turn runs without bash, grep and glob, so the facade is its only search. An impl with `--access full` never runs strict ([xr.session.Kind.Impl] refuses it), so it keeps omp's full tool set.
public record Omp() implements SessionHarness {
    public String name() {
        return "omp";
    }

    public ModelCatalog catalog() throws IOException, InterruptedException {
        return ModelCatalog.load();
    }

    public List<String> command(TurnSpec.Agent turn) throws IOException {
        var review = turn.review();
        var runDir = turn.runDir();
        var cmd = new ArrayList<>(List.of("omp", "-p", "--mode", "json",
                "--model", review.model(), "--thinking", turn.thinking().key(),
                "--config", runDir.resolve("overlay.yml").toString(),
                "--append-system-prompt", Files.readString(runDir.resolve("nudge.md")),
                "--max-time", turn.maxTimeArg()));
        if (turn.nav() == Ide.Nav.IDE_ONLY) {
            cmd.add("--tools=" + (turn.kind().edits() ? "read,edit,write" : "read"));
        }
        for (var d : review.addDirs()) {
            cmd.addAll(List.of("--add-dir", d.toString()));
        }
        // Each run keeps its omp session in its own directory: in print mode omp otherwise continues the newest session for the working directory, so a new review or impl run landed inside the previous run's conversation (seen 2026-10-01).
        var sessions = runDir.resolve("sessions");
        Files.createDirectories(sessions);
        cmd.addAll(List.of("--session-dir", sessions.toString()));
        review.session().ifPresent(s -> cmd.addAll(List.of("--resume", s.value())));
        cmd.add(turn.message());
        return cmd;
    }

    public void env(Map<String, String> env, Ide.Nav nav) {
        if (nav.ide()) {
            IntelliJ.facadeEnv(env);
        }
    }

    @Override
    public void env(Map<String, String> env, Ide.Nav nav, TurnSpec turn) {
        env(env, nav);
        if (nav.ide() && turn instanceof TurnSpec.Agent a && !a.kind().edits()) {
            env.put("IDEA_FACADE_READ_ONLY", "true");
        }
    }

    /// Fails fast if omp renamed the flags xr depends on, instead of wasting a model turn.
    public static void checkOmpFlags() throws IOException, InterruptedException {
        var help = exec(List.of("omp", "--help"));
        for (var flag : List.of("--model=", "--thinking=", "--mode=", "--resume=", "--config=", "--append-system-prompt=", "--max-time=",
                "--session-dir=")) {
            if (!help.contains(flag)) {
                throw new UserError("omp --help no longer lists " + flag + "; update Xr.java");
            }
        }
    }
}
