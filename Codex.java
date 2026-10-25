package xr;

import static xr.Xr.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/// codex exec in JSON mode: read-only for reviews, workspace-write for impl. The nudge leads the first prompt, as it does for agy; resumed turns go to the same thread by id. Codex runs without IDE tools.
record Codex() implements Harness {
    public String name() {
        return "codex";
    }

    /// The models in ~/.codex/models_cache.json that codex lists for selection, with the effort levels each supports.
    public ModelCatalog catalog() throws IOException {
        var file = HOME.resolve(".codex/models_cache.json");
        if (!Files.isRegularFile(file)) throw new UserError("no " + file + "; run codex once so it writes its model list");
        var models = new ArrayList<Model>();
        if (Json.parse(Files.readString(file)) instanceof Json.Obj root && root.get("models") instanceof Json.Arr(List<Json> list)) {
            for (var item : list) {
                if (!(item instanceof Json.Obj m) || m.str("slug") == null || !"list".equals(m.str("visibility"))) continue;
                var levels = new ArrayList<Effort>();
                if (m.get("supported_reasoning_levels") instanceof Json.Arr(List<Json> items)) {
                    for (var level : items) {
                        if (level instanceof Json.Obj o && o.str("effort") != null) Effort.of(o.str("effort")).ifPresent(levels::add);
                    }
                }
                models.add(new Model(m.str("slug"), List.copyOf(levels)));
            }
        }
        return new ModelCatalog(List.copyOf(models));
    }

    public boolean supportsIde() {
        return false;
    }

    public List<String> command(Review review, int n, Path runDir, String message, String thinking, String maxTime, boolean ide)
            throws IOException {
        var sandbox = review.kind().equals("impl") ? "workspace-write" : "read-only";
        var last = runDir.resolve("turn-" + n + "-last.md").toString();
        var effort = "model_reasoning_effort=\"" + thinking + "\"";
        var schema = review.kind().equals("plan")
                ? List.of("--output-schema", template("plan-verdict.schema.json").toAbsolutePath().toString())
                : List.<String>of();
        if (review.session() == null) {
            var prompt = Files.readString(runDir.resolve("nudge.md")) + "\n---\n\n" + message;
            var cmd = new ArrayList<>(List.of("codex", "exec", "--json", "-s", sandbox, "-C", review.project(),
                    "--ignore-user-config", "--skip-git-repo-check", "-o", last, "-m", review.model(), "-c", effort));
            cmd.addAll(schema);
            cmd.add(prompt);
            return cmd;
        }
        // resume has no -s and no -C: the sandbox is a config override, and the process directory is the project
        var cmd = new ArrayList<>(List.of("codex", "exec", "resume", review.session(), "--json",
                "-c", "sandbox_mode=\"" + sandbox + "\"", "--ignore-user-config", "--skip-git-repo-check", "-o", last,
                "-m", review.model(), "-c", effort));
        cmd.addAll(schema);
        cmd.add(message);
        return cmd;
    }

    public void env(Map<String, String> env, boolean ide) {
    }

    /// The thread id from `thread.started`, the last agent message, and the command and MCP calls (labelled like omp's).
    public TurnResult parse(Path runDir, int n) throws IOException {
        var log = runDir.resolve("turn-" + n + ".jsonl");
        if (!Files.exists(log)) return new TurnResult(Optional.empty(), "", List.of());
        String session = null;
        var text = "";
        var tools = new ArrayList<String>();
        for (var line : Files.readAllLines(log)) {
            if (line.isBlank() || !line.startsWith("{")) continue;
            if (!(Json.tryParse(line).orElse(null) instanceof Json.Obj ev)) continue; // a line still being written
            switch (Optional.ofNullable(ev.str("type")).orElse("")) {
                case "thread.started" -> session = ev.str("thread_id");
                case "item.completed" -> {
                    if (ev.get("item") instanceof Json.Obj item) {
                        switch (Optional.ofNullable(item.str("type")).orElse("")) {
                            case "agent_message" -> text = Optional.ofNullable(item.str("text")).orElse(text);
                            case "command_execution" -> tools.add("Bash: " + item.str("command"));
                            case "mcp_tool_call" -> tools.add("mcp__" + item.str("server") + "_" + item.str("tool"));
                            default -> { }
                        }
                    }
                }
                default -> { }
            }
        }
        return new TurnResult(Optional.ofNullable(session), text, List.copyOf(tools));
    }
}
