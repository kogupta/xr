package xr;

import static xr.Xr.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/// claude -p in stream-json. Every turn carries the same settings: hooks, plugins and the output style are off, and only the project's settings load. A review reads the repo and runs read-only git; impl may edit and runs the brief's `## Build` command. Deny rules win over the project's allow rules, so git writes and file edits stay blocked.
record Claude() implements Harness {
    static final List<String> READ_ONLY_GIT = List.of("Bash(git diff:*)", "Bash(git log:*)", "Bash(git show:*)",
            "Bash(git status:*)", "Bash(git blame:*)");
    static final List<String> GIT_WRITES = List.of("Bash(git * --output*)", "Bash(git commit:*)", "Bash(git push:*)",
            "Bash(git checkout:*)", "Bash(git reset:*)", "Bash(git stash:*)", "Bash(git apply:*)", "Bash(git restore:*)");
    static final List<String> IDE_READ_ONLY = List.of("find", "symbol", "read_batch", "diagnostics", "test", "project_outline",
            "structural_search", "search_text", "idea_facade_status");
    static final List<Effort> LEVELS = List.of(Effort.LOW, Effort.MEDIUM, Effort.HIGH, Effort.XHIGH, Effort.MAX);

    public String name() {
        return "claude";
    }

    /// The aliases `claude --model` takes, each with the levels `claude --effort` takes.
    public ModelCatalog catalog() {
        return new ModelCatalog(Stream.of("opus", "sonnet", "haiku", "fable").map(id -> new Model(id, LEVELS)).toList());
    }

    public boolean supportsIde() {
        return true;
    }

    public List<String> command(Review review, int n, Path runDir, String message, String thinking, String maxTime, boolean ide)
            throws IOException {
        var impl = review.kind().equals("impl");
        var tools = new ArrayList<>(List.of("Read", "Grep", "Glob", "Bash"));
        var allow = new ArrayList<>(READ_ONLY_GIT);
        var deny = new ArrayList<>(GIT_WRITES);
        if (impl) {
            tools.addAll(List.of("Edit", "Write", "NotebookEdit"));
            allow.add("Bash(" + build(Files.readString(runDir.resolve("brief.md"))) + ")");
        } else {
            deny.addAll(List.of("Edit", "Write", "NotebookEdit"));
        }
        var cmd = new ArrayList<>(List.of("claude", "-p", "--output-format", "stream-json", "--verbose",
                "--permission-mode", impl ? "acceptEdits" : "dontAsk", "--permission-prompts", "none",
                "--strict-mcp-config", "--settings", "{\"disableAllHooks\":true,\"outputStyle\":\"default\"}",
                "--setting-sources", "project", "--model", review.model(), "--effort", thinking,
                "--append-system-prompt", Files.readString(runDir.resolve("nudge.md")),
                "--tools", String.join(",", tools)));
        if (review.kind().equals("plan")) {
            cmd.addAll(List.of("--json-schema", Files.readString(template("plan-verdict.schema.json"))));
        }
        if (ide) {
            cmd.addAll(List.of("--mcp-config", facadeConfig(Path.of(review.project())).orElseThrow().toString()));
            IDE_READ_ONLY.forEach(t -> allow.add("mcp__idea-facade4j__" + t));
            if (impl) List.of("refactor", "edit").forEach(t -> allow.add("mcp__idea-facade4j__" + t));
        }
        cmd.add("--allowedTools");
        cmd.addAll(allow);
        cmd.add("--disallowedTools");
        cmd.addAll(deny);
        if (review.session() != null) cmd.addAll(List.of("--resume", review.session()));
        cmd.add("--"); // the message follows `--` so the variadic flags above cannot take it
        cmd.add(message);
        return cmd;
    }

    public void env(Map<String, String> env, boolean ide) {
        env.keySet().removeIf(k -> k.equals("CLAUDECODE") || k.startsWith("CLAUDE_CODE_")); // the caller's session is not this one
        if (ide) {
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
        for (var line : Files.readAllLines(log)) {
            if (line.isBlank() || !line.startsWith("{")) continue;
            if (!(Json.tryParse(line).orElse(null) instanceof Json.Obj ev)) continue; // a line still being written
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
                Optional.ofNullable(structured));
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
    static String build(String brief) {
        var section = "";
        var inFence = false;
        for (var line : brief.lines().toList()) {
            if (line.strip().startsWith("```")) {
                inFence = !inFence;
                continue;
            }
            if (!inFence && line.startsWith("#")) {
                section = line.replaceFirst("^#+\\s*", "").strip().toLowerCase();
                continue;
            }
            var text = line.strip().replace("`", "").strip();
            if (section.equals("build") && !text.isEmpty()) return text;
        }
        throw new UserError("a claude impl brief needs a \"## Build\" section with the build and test command");
    }
}
