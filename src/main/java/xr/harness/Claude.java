package xr.harness;

import xr.cli.UserError;
import xr.envelope.Envelope;
import xr.ide.Ide;
import xr.ide.IntelliJ;
import xr.json.Json;
import xr.markdown.Markdown;
import xr.model.Effort;
import xr.model.Model;
import xr.model.ModelCatalog;
import xr.session.Kind;
import xr.session.TurnResult;
import xr.session.TurnSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static xr.ide.IntelliJ.facadeConfig;

/// claude -p in stream-json. Every turn carries the same settings: hooks, plugins and the output style are off, and only the project's settings load. A review reads the repo and runs read-only git; impl may edit and runs the brief's `## Build` command; impl with `--access full` runs any Bash command and may commit. Deny rules win over the project's allow rules, so git writes and file edits stay blocked.
public record Claude() implements SessionHarness {
    static final List<String> READ_ONLY_GIT = List.of("Bash(git diff:*)", "Bash(git log:*)", "Bash(git show:*)",
            "Bash(git status:*)", "Bash(git blame:*)");
    /// dontAsk denies whatever would prompt: reads outside the project (oracle clones in /tmp, sibling worktrees), `git -C`, and rg, which is not in the built-in read-only set.
    static final List<String> READ_ONLY_EXTRA = List.of("Read(~/depot/**)", "Read(//tmp/**)", "Bash(rg:*)",
            "Bash(git -C * diff:*)", "Bash(git -C * log:*)", "Bash(git -C * show:*)", "Bash(git -C * status:*)", "Bash(git -C * blame:*)");
    static final List<String> GIT_WRITES = List.of("Bash(git * --output*)", "Bash(git commit:*)", "Bash(git push:*)",
            "Bash(git checkout:*)", "Bash(git reset:*)", "Bash(git stash:*)", "Bash(git apply:*)", "Bash(git restore:*)");
    /// With `--access full` every Bash command is allowed, so the git writes that reach a remote, leave the branch or rewrite its history are denied by name, on top of [#GIT_WRITES] without `git commit`; `git commit` and `git merge` stay allowed. Exact prefixes only: a glob before the subcommand would also match commit messages, so forms with global options (`git -C . push`) or reordered flags escape these rules, and the nudge is the guard.
    static final List<String> FULL_ACCESS_GIT_DENY = List.of("Bash(git commit --amend:*)", "Bash(git rebase:*)", "Bash(git switch:*)", "Bash(git branch:*)",
            "Bash(git pull:*)", "Bash(git remote:*)", "Bash(git tag:*)");
    static final List<Effort> LEVELS = List.of(Effort.LOW, Effort.MEDIUM, Effort.HIGH, Effort.XHIGH, Effort.MAX);

    public String name() {
        return "claude";
    }

    /// The aliases `claude --model` takes, each with the levels `claude --effort` takes.
    public ModelCatalog catalog() {
        return new ModelCatalog(Stream.of("opus", "sonnet", "haiku", "fable").map(id -> new Model(id, LEVELS)).toList());
    }

    public List<String> command(TurnSpec.Agent turn) throws IOException {
        var review = turn.review();
        var runDir = turn.runDir();
        var impl = turn.kind() instanceof Kind.Impl;
        // With --ide strict the facade is the only search: no Grep or Glob, and Bash keeps only the rules below.
        var tools = new ArrayList<>(turn.nav() == Ide.Nav.IDE_ONLY ? List.of("Read", "Bash") : List.of("Read", "Grep", "Glob", "Bash"));
        var allow = new ArrayList<>(READ_ONLY_GIT);
        allow.addAll(READ_ONLY_EXTRA);
        var deny = new ArrayList<>(GIT_WRITES);
        if (turn.kind().fullAccess()) {
            tools.addAll(List.of("Edit", "Write", "NotebookEdit"));
            allow.add("Bash");
            deny.remove("Bash(git commit:*)");
            deny.addAll(FULL_ACCESS_GIT_DENY);
        } else if (impl) {
            tools.addAll(List.of("Edit", "Write", "NotebookEdit"));
            allow.add("Bash(" + build(Files.readString(runDir.resolve("brief.md"))) + ")");
        } else {
            deny.addAll(List.of("Edit", "Write", "NotebookEdit"));
        }
        var cmd = new ArrayList<>(List.of("claude", "-p", "--output-format", "stream-json", "--verbose",
                "--permission-mode", impl ? "acceptEdits" : "dontAsk", "--permission-prompts", "none",
                "--strict-mcp-config", "--settings", "{\"disableAllHooks\":true,\"outputStyle\":\"default\"}",
                "--setting-sources", "project", "--model", review.model(), "--effort", turn.thinking().key(),
                "--append-system-prompt", Files.readString(runDir.resolve("nudge.md")),
                "--tools", String.join(",", tools)));
        // every turn ends with an envelope: a verdict payload for plan and review turns, a report for impl
        cmd.addAll(List.of("--json-schema", Envelope.schema(turn.kind().expect())));
        if (turn.nav().ide()) {
            var mcpFile = writeClaudeMcpConfig(runDir, review.project(), impl);
            cmd.addAll(List.of("--mcp-config", mcpFile.toString()));
            IntelliJ.facadeTools(impl).forEach(t -> allow.add("mcp__idea-facade4j__" + t));
        } else {
            var emptyMcp = runDir.resolve("mcp-empty.json");
            Files.writeString(emptyMcp, "{\"mcpServers\":{}}\n");
            cmd.addAll(List.of("--mcp-config", emptyMcp.toString()));
        }
        if (!review.addDirs().isEmpty()) {
            cmd.add("--add-dir");
            review.addDirs().forEach(d -> cmd.add(d.toString()));
        }
        cmd.add("--allowedTools");
        cmd.addAll(allow);
        cmd.add("--disallowedTools");
        cmd.addAll(deny);
        review.session().ifPresent(id -> cmd.addAll(List.of("--resume", id.value())));
        // a first turn runs under the id xr chose and recorded in the launch event, so a lost first turn can still be resumed
        if (review.session().isEmpty()) turn.newSession().ifPresent(id -> cmd.addAll(List.of("--session-id", id.value())));
        cmd.add("--"); // the message follows `--` so the variadic flags above cannot take it
        cmd.add(turn.message());
        return cmd;
    }

    /// Writes a per-turn isolated Claude MCP config pointing at `/mcp-ro` (review/plan) or `/mcp` (impl) when HTTP is configured, or stdio with `--read-only` for non-edit turns.
    static Path writeClaudeMcpConfig(Path runDir, Path project, boolean edits) throws IOException {
        var server = IntelliJ.facadeServer(facadeConfig(project).orElseThrow());
        var target = runDir.resolve("mcp.json");
        if (server.url().isPresent()) {
            var endpoint = IntelliJ.facadeEndpointUrl(server.url().get(), edits);
            Files.writeString(target, Json.write(Map.of("mcpServers", Map.of("idea-facade4j",
                    Map.of("type", "http", "url", endpoint)))) + "\n");
        } else {
            var args = new ArrayList<>(server.args());
            if (!edits && !args.contains("--read-only")) args.add("--read-only");
            var entry = new java.util.LinkedHashMap<String, Object>();
            entry.put("type", "stdio");
            entry.put("command", server.command());
            entry.put("args", args);
            if (!server.env().isEmpty()) entry.put("env", server.env());
            Files.writeString(target, Json.write(Map.of("mcpServers", Map.of("idea-facade4j", entry))) + "\n");
        }
        return target;
    }

    public void env(Map<String, String> env, Ide.Nav nav) {
        env.keySet().removeIf(k -> k.equals("CLAUDECODE") || k.startsWith("CLAUDE_CODE_")); // the caller's session is not this one
        if (nav.ide()) {
            IntelliJ.facadeEnv(env);
        }
    }

    /// The session id from the init event, the result text (else the last assistant text), and the tool calls.
    public TurnResult parse(Path runDir, int n) throws IOException {
        var log = runDir.resolve("turn-" + n + ".jsonl");
        if (!Files.exists(log)) return new TurnResult(Optional.empty(), "", List.of());
        String session = null;
        String result = null;
        Json structured = null;
        var text = "";
        var tools = new ArrayList<String>();
        var parsed = false;
        for (var line : Files.readAllLines(log)) {
            if (line.isBlank() || !line.startsWith("{")) continue;
            if (!(Json.tryParse(line).orElse(null) instanceof Json.Obj ev)) continue; // a line still being written
            parsed = true;
            if (ev.str("session_id") != null) session = ev.str("session_id");
            switch (Optional.ofNullable(ev.str("type")).orElse("")) {
                case "assistant" -> {
                    if (ev.get("message") instanceof Json.Obj msg && msg.get("content") instanceof Json.Arr(List<Json> parts)) {
                        for (var part : parts) {
                            if (!(part instanceof Json.Obj block)) continue;
                            switch (Optional.ofNullable(block.str("type")).orElse("")) {
                                case "text" -> {
                                    if (block.str("text") != null && !block.str("text").isBlank()) text = block.str("text");
                                }
                                case "tool_use" -> tools.add(toolLabel(block));
                                default -> { }
                            }
                        }
                    }
                }
                case "result" -> {
                    result = ev.str("result");
                    if (ev.get("structured_output") instanceof Json.Obj so) structured = so;
                }
                default -> { }
            }
        }
        return new TurnResult(Optional.ofNullable(session), result != null && !result.isBlank() ? result : text, List.copyOf(tools),
                Optional.ofNullable(structured), parsed);
    }

    /// The assistant's text blocks and tool calls in order, one line each.
    @Override
    public List<String> digest(Path runDir, int n) throws IOException {
        var log = runDir.resolve("turn-" + n + ".jsonl");
        var out = new ArrayList<String>();
        if (!Files.exists(log)) return out;
        for (var line : Files.readAllLines(log)) {
            if (line.isBlank() || !line.startsWith("{")) continue;
            if (!(Json.tryParse(line).orElse(null) instanceof Json.Obj ev) || !"assistant".equals(ev.str("type"))) continue;
            if (!(ev.get("message") instanceof Json.Obj msg) || !(msg.get("content") instanceof Json.Arr(List<Json> parts))) continue;
            for (var part : parts) {
                if (!(part instanceof Json.Obj block)) continue;
                switch (Optional.ofNullable(block.str("type")).orElse("")) {
                    case "text" -> {
                        if (block.str("text") != null && !block.str("text").isBlank()) out.add(xr.session.EventLog.say(block.str("text")));
                    }
                    case "tool_use" -> out.add(xr.session.EventLog.tool(toolLabel(block)));
                    default -> { }
                }
            }
        }
        return out;
    }

    /// `Bash: <command>`, or the tool name; an IDE facade call is labelled as omp labels it (mcp__idea_facade4j_<tool>).
    static String toolLabel(Json.Obj block) {
        var name = Optional.ofNullable(block.str("name")).orElse("?");
        if (name.equals("Bash") && block.get("input") instanceof Json.Obj input && input.str("command") != null) {
            return "Bash: " + input.str("command");
        }
        return name.replace("__idea-facade4j__", "__idea-facade4j_");
    }

    /// The `## Build` command of a brief: the first non-blank line under the heading, with backticks and fences dropped.
    public static String build(String brief) {
        return Markdown.section(brief, "build").stream()
                .flatMap(s -> s.lines().stream())
                .filter(l -> !l.strip().startsWith("```"))
                .map(l -> l.strip().replace("`", "").strip())
                .filter(t -> !t.isEmpty())
                .findFirst()
                .orElseThrow(() -> new UserError("a claude impl brief needs a \"## Build\" section with the build and test command"));
    }
}
