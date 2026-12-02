package xr.harness;

import xr.cli.UserError;
import xr.envelope.Envelope;
import xr.ide.Ide;
import xr.ide.IntelliJ;
import xr.json.Json;
import xr.model.Effort;
import xr.model.Model;
import xr.model.ModelCatalog;
import xr.session.TurnResult;
import xr.session.TurnSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import static xr.cli.Env.HOME;
import static xr.ide.IntelliJ.facadeConfig;

/// codex exec in JSON mode: read-only for reviews and plans, workspace-write for impl, danger-full-access for impl with `--access full`. The nudge leads the first prompt, as it does for agy; resumed turns go to the same thread by id. IDE tools come from `-c mcp_servers` overrides, since codex runs with --ignore-user-config; codex has no `--ide strict`, because its shell is the only way it reads files.
public record Codex() implements SessionHarness {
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

    public List<String> command(TurnSpec.Agent turn) throws IOException {
        var review = turn.review();
        var runDir = turn.runDir();
        var sandbox = turn.kind().fullAccess() ? "danger-full-access" : turn.kind().edits() ? "workspace-write" : "read-only";
        var last = runDir.resolve("turn-" + turn.n() + "-last.md").toString();
        var config = new ArrayList<>(List.of("-c", "model_reasoning_effort=\"" + turn.thinking().key() + "\""));
        if (turn.nav().ide()) config.addAll(facade(review.project(), turn.kind().edits()));
        // every turn ends with an envelope; codex reads the schema from a file, so it goes into the run directory
        var schema = Files.writeString(runDir.resolve("envelope.schema.json"), Envelope.schema(turn.kind().expect()));
        config.addAll(List.of("--output-schema", schema.toString()));
        if (review.session().isEmpty()) {
            var prompt = Files.readString(runDir.resolve("nudge.md")) + "\n---\n\n" + turn.message();
            var cmd = new ArrayList<>(List.of("codex", "exec", "--json", "-s", sandbox, "-C", review.project().toString(),
                    "--ignore-user-config", "--skip-git-repo-check", "-o", last, "-m", review.model()));
            cmd.addAll(config);
            cmd.add(prompt);
            return cmd;
        }
        // resume has no -s and no -C: the sandbox is a config override, and the process directory is the project
        var cmd = new ArrayList<>(List.of("codex", "exec", "resume", review.session().get().value(), "--json",
                "-c", "sandbox_mode=\"" + sandbox + "\"", "--ignore-user-config", "--skip-git-repo-check", "-o", last,
                "-m", review.model()));
        cmd.addAll(config);
        cmd.add(turn.message());
        return cmd;
    }

    /// `-c` overrides that register the project's idea-facade4j server for this run only, selecting `/mcp-ro` for review/plan or `/mcp` for impl when HTTP is configured.
    static List<String> facade(Path project, boolean edits) throws IOException {
        var server = IntelliJ.facadeServer(facadeConfig(project).orElseThrow());
        var key = "mcp_servers.idea-facade4j.";
        if (server.url().isPresent()) {
            var endpoint = IntelliJ.facadeEndpointUrl(server.url().get(), edits);
            return List.of("-c", key + "url=" + Json.quote(endpoint),
                    "-c", key + "default_tools_approval_mode=\"approve\"",
                    "-c", key + "enabled_tools=" + toml(IntelliJ.facadeTools(edits)));
        }
        var env = new LinkedHashMap<>(server.env());
        IntelliJ.facadeEnv(env);
        var args = new ArrayList<>(server.args());
        if (!edits && !args.contains("--read-only")) args.add("--read-only");
        return List.of("-c", key + "command=" + Json.quote(server.command()),
                "-c", key + "args=" + toml(args),
                "-c", key + "env=" + env.entrySet().stream().map(e -> Json.quote(e.getKey()) + "=" + Json.quote(e.getValue()))
                        .collect(Collectors.joining(",", "{", "}")),
                "-c", key + "startup_timeout_sec=30", // the facade's cold start is longer than codex's default
                // codex exec runs with approval policy never, which rejects any MCP call that needs approval
                "-c", key + "default_tools_approval_mode=\"approve\"",
                "-c", key + "enabled_tools=" + toml(IntelliJ.facadeTools(edits)));
    }

    /// A TOML array of strings. TOML basic strings take JSON's escapes.
    static String toml(List<String> items) {
        return items.stream().map(Json::quote).collect(Collectors.joining(",", "[", "]"));
    }

    public void env(Map<String, String> env, Ide.Nav nav) {
    }

    public Optional<String> refuses(Ide mode) {
        return mode == Ide.STRICT ? Optional.of("--ide strict cannot take the shell away from codex; use --ide require") : Optional.empty();
    }

    /// The thread id from `thread.started`, the last agent message, and the command and MCP calls (labelled like omp's).
    public TurnResult parse(Path runDir, int n) throws IOException {
        var log = runDir.resolve("turn-" + n + ".jsonl");
        if (!Files.exists(log)) return new TurnResult(Optional.empty(), "", List.of());
        String session = null;
        var text = "";
        var tools = new ArrayList<String>();
        var parsed = false;
        for (var line : Files.readAllLines(log)) {
            if (line.isBlank() || !line.startsWith("{")) continue;
            if (!(Json.tryParse(line).orElse(null) instanceof Json.Obj ev)) continue; // a line still being written
            parsed = true;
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
        return new TurnResult(Optional.ofNullable(session), text, List.copyOf(tools), Optional.empty(), parsed);
    }

    /// The agent messages and finished commands and MCP calls in order, one line each.
    @Override
    public List<String> digest(Path runDir, int n) throws IOException {
        var log = runDir.resolve("turn-" + n + ".jsonl");
        var out = new ArrayList<String>();
        if (!Files.exists(log)) return out;
        for (var line : Files.readAllLines(log)) {
            if (line.isBlank() || !line.startsWith("{")) continue;
            if (!(Json.tryParse(line).orElse(null) instanceof Json.Obj ev) || !"item.completed".equals(ev.str("type")) || !(ev.get("item") instanceof Json.Obj item)) continue;
            switch (Optional.ofNullable(item.str("type")).orElse("")) {
                case "agent_message" -> {
                    if (item.str("text") != null && !item.str("text").isBlank()) out.add(xr.session.EventLog.say(item.str("text")));
                }
                case "command_execution" -> out.add(xr.session.EventLog.tool("Bash: " + item.str("command")));
                case "mcp_tool_call" -> out.add(xr.session.EventLog.tool("mcp__" + item.str("server") + "_" + item.str("tool")));
                default -> { }
            }
        }
        return out;
    }
}
