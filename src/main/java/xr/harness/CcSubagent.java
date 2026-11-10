package xr.harness;

import xr.cli.UserError;
import xr.ide.Ide;
import xr.model.Effort;
import xr.model.Model;
import xr.model.ModelCatalog;
import xr.session.TurnResult;
import xr.session.TurnSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/// A Claude Code subagent as a session participant: `xr record --harness cc-subagent` appends its final report as a session of one ended turn, so `xr list`, `result`, `calib` and `label` cover it. xr never runs it: a launch, an ask or a reply on such a session is refused before any turn starts. Its turn "log" is the report, `turn-<n>-report.md`.
public record CcSubagent() implements SessionHarness {
    public String name() {
        return "cc-subagent";
    }

    static UserError notRunnable() {
        return new UserError("a cc-subagent session is a recorded Claude Code subagent report (xr record); xr cannot run a turn of it");
    }

    public List<String> command(TurnSpec.Agent turn) {
        throw notRunnable();
    }

    public ModelCatalog catalog() {
        return new ModelCatalog(List.of());
    }

    /// Any model id the subagent reported, with any thinking level: xr does not run it, so there is no catalog to check.
    @Override
    public Model resolve(String model, Effort thinking) {
        if (model == null || model.isBlank()) throw new UserError("--model needs the subagent's model id");
        return new Model(model, List.of(Effort.values()));
    }

    @Override
    public Optional<String> refuses(Ide mode) {
        return mode == Ide.OFF ? Optional.empty() : Optional.of("a cc-subagent session has no ide mode");
    }

    public void env(Map<String, String> env, Ide.Nav nav) {
    }

    /// The recorded report, as one message.
    @Override
    public List<String> digest(Path runDir, int n) throws IOException {
        var text = parse(runDir, n).finalText();
        return text.isBlank() ? List.of() : List.of(xr.session.EventLog.say(text));
    }

    /// The recorded report as the turn's final text; the subagent's agent id, when recorded, is its session id.
    @Override
    public TurnResult parse(Path runDir, int n) throws IOException {
        var report = runDir.resolve("turn-" + n + "-report.md");
        if (!Files.exists(report)) return new TurnResult(Optional.empty(), "", List.of());
        var agent = runDir.resolve("agent-id");
        var session = Files.exists(agent) ? Optional.of(Files.readString(agent).strip()).filter(s -> !s.isEmpty()) : Optional.<String>empty();
        return new TurnResult(session, Files.readString(report), List.of(), Optional.empty(), true);
    }
}
