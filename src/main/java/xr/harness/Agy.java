package xr.harness;

import xr.cli.UserError;
import xr.ide.Ide;
import xr.model.ModelCatalog;
import xr.session.Kind;
import xr.session.TurnSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static xr.process.Processes.exec;

public record Agy() implements ChoreHarness, SessionHarness {
    public String name() {
        return "agy";
    }

    public ModelCatalog catalog() throws IOException, InterruptedException {
        return AgyModels.catalog(AgyModels.load());
    }

    public List<String> command(TurnSpec.Agent turn) throws IOException {
        return command(turn, turn.review().model() + "-" + turn.thinking().key(), !turn.kind().edits());
    }

    public List<String> command(TurnSpec.Chore turn) throws IOException {
        return command(turn, turn.review().model(), false);
    }

    /// agy has no system-prompt flag, so the nudge leads the first message; resumed turns go to the same conversation by id (never `-c`, which continues the workspace's newest one). Non-edit sessions pass `--mode plan`, and all `review.addDirs()` are forwarded via `--add-dir` on initial and resumed turns. `-p` takes the prompt as its value, so it comes last.
    private List<String> command(TurnSpec turn, String model, boolean readOnly) throws IOException {
        var review = turn.review();
        var cmd = new ArrayList<>(List.of("agy", "--model", model, "--output-format", "stream-json",
                "--disable-slash-commands", "--print-timeout", turn.maxTimeArg()));
        if (readOnly) {
            cmd.addAll(List.of("--mode", "plan"));
        }
        for (var dir : review.addDirs()) {
            cmd.addAll(List.of("--add-dir", dir.toString()));
        }
        var prompt = turn.message();
        if (review.session().isPresent()) {
            cmd.addAll(List.of("--conversation", review.session().get().value()));
        } else {
            prompt = Files.readString(turn.runDir().resolve("nudge.md")) + "\n---\n\n" + turn.message();
        }
        cmd.addAll(List.of("-p", prompt));
        return cmd;
    }

    public Optional<String> refuses(Ide mode) {
        return mode == Ide.STRICT
                ? Optional.of("--ide strict: the agy harness cannot disable built-in search tools per turn; use --ide require, auto, or off")
                : Optional.empty();
    }

    public void env(Map<String, String> env, Ide.Nav nav) {
    }

    /// Ambient MCP safety check for nonisolated agy turns. Never mutates global agy config.
    public static boolean hasEnabledFacade(String mcpListOutput) {
        return parseMcpLines(mcpListOutput).stream()
                .anyMatch(e -> e.enabled() && (e.name().equals("idea-facade4j") || e.isReadOnlyFacade()));
    }

    public static Optional<String> validateAmbientMcp(String mcpListOutput, Kind.Agent kind) {
        var entries = parseMcpLines(mcpListOutput);
        var enabledIde = entries.stream()
                .filter(McpEntry::enabled)
                .filter(McpEntry::isIdeServer)
                .toList();

        if (kind.ide() == Ide.OFF && !enabledIde.isEmpty()) {
            return Optional.of("--ide off cannot suppress globally enabled agy IDE MCP server(s) "
                    + enabledIde.stream().map(e -> e.name() + "(" + e.target() + ")").toList()
                    + " (agy has no per-turn MCP isolation; disable them via `agy mcp disable` or use --ide auto)");
        }

        if (!kind.edits()) {
            var mutating = enabledIde.stream().filter(e -> !e.isReadOnlyFacade()).toList();
            if (!mutating.isEmpty()) {
                return Optional.of("agy " + kind.key() + " is read-only, but ambient agy MCP server(s) "
                        + mutating.stream().map(e -> e.name() + "(" + e.target() + ")").toList()
                        + " can mutate files (agy has no per-turn MCP isolation; point idea-facade4j at /mcp-ro or --read-only and disable raw/aliased mutating IDE servers)");
            }
        }

        if (kind.ide() == Ide.REQUIRE && enabledIde.stream().noneMatch(e -> e.name().equals("idea-facade4j") || e.isReadOnlyFacade())) {
            return Optional.of("--ide require for agy needs an enabled `idea-facade4j` server in `agy mcp list`");
        }
        return Optional.empty();
    }

    public static String loadMcpList() throws IOException, InterruptedException {
        return exec(List.of("agy", "mcp", "list"));
    }

    record McpEntry(String name, String type, boolean enabled, String target) {
        boolean isIdeServer() {
            var n = name.toLowerCase();
            var t = target.toLowerCase();
            return n.equals("idea-facade4j") || n.equals("idea") || n.equals("intellij-index")
                    || t.contains("idea-facade") || t.contains(":29170") || t.contains(":29171") || t.contains(":64342")
                    || t.contains("/index-mcp") || ((t.contains("127.0.0.1") || t.contains("localhost")) && (t.endsWith("/mcp") || t.endsWith("/mcp-ro")));
        }

        boolean isReadOnlyFacade() {
            var t = target.toLowerCase();
            return t.endsWith("/mcp-ro") || (t.contains("idea-facade") && t.contains("--read-only"));
        }
    }

    static List<McpEntry> parseMcpLines(String output) {
        var out = new ArrayList<McpEntry>();
        if (output == null) return out;
        for (var line : output.lines().toList()) {
            var trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("NAME")) continue;
            var parts = trimmed.split("\\s+", 4);
            if (parts.length < 4) continue;
            out.add(new McpEntry(parts[0], parts[1], parts[2].equalsIgnoreCase("enabled"), parts[3]));
        }
        return out;
    }
}
