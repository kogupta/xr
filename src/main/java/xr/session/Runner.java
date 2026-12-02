package xr.session;

import xr.chore.Chore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

import static xr.cli.Env.resource;

/// What every turn shares: its time budgets, its run directory and the nudge and overlay written into it before each launch.
public final class Runner {
    private Runner() {}

    /// Extra time after a turn's `--max-time` before xr kills it: omp and agy stop themselves at max-time, codex and claude have no such flag. XR_KILL_GRACE_S (tests) replaces it.
    static final Duration KILL_GRACE = seconds("XR_KILL_GRACE_S").orElse(Duration.ofMinutes(2));

    /// The post-processing budget for parsing and validating a turn's answer, apart from a chore's acceptance command. XR_PARSE_BUDGET_S (tests) replaces it.
    static final Duration PARSE_BUDGET = seconds("XR_PARSE_BUDGET_S").orElse(Duration.ofMinutes(2));

    /// What `RuntimeMaxSec` adds on top of the budgets: it is only the backstop for a hung supervisor.
    static final Duration BACKSTOP = Duration.ofSeconds(60);

    public static Optional<Duration> seconds(String env) {
        return Optional.ofNullable(System.getenv(env)).filter(s -> !s.isBlank()).map(s -> Duration.ofSeconds(Long.parseLong(s.strip())));
    }

    /// Worker execution and post-processing have separate budgets: parsing and validation, plus a chore's acceptance command.
    static Duration postBudget(Kind kind) {
        return kind instanceof Kind.Chore ? PARSE_BUDGET.plus(Chore.ACCEPTANCE_TIMEOUT) : PARSE_BUDGET;
    }

    /// The unit's `RuntimeMaxSec`: max-time, kill grace, post-processing budget and the backstop.
    static Duration runtimeMax(Duration maxTime, Duration postBudget) {
        return maxTime.plus(KILL_GRACE).plus(postBudget).plus(BACKSTOP);
    }

    /// Semantic (IDE symbol graph) vs text-search calls, so drift towards grep shows up after every turn.
    public static String navMix(List<String> tools) {
        // Facade tools are labelled mcp__idea_facade4j_<tool> (see toolLabel).
        long semantic = tools.stream().filter(t -> t.contains("facade4j_symbol") || t.contains("facade4j_find")).count();
        long text = tools.stream().filter(t -> t.contains("facade4j_search_text") || t.equals("grep") || t.equals("glob")).count();
        return "semantic=" + semantic + " text=" + text + (text > 2 * Math.max(1, semantic) ? "  (text-heavy)" : "");
    }

    static void writeRunConfig(Path runDir, Path project, Kind kind, boolean ide) throws IOException {
        // omp's default MCP startup window (250ms) is shorter than the facade's cold start; when IDE is off/skipped, disable project .mcp.json discovery in the per-turn overlay.
        var overlay = ide
                ? "mcp:\n  startupTimeoutMs: 15000\n"
                : "mcp:\n  enableProjectConfig: false\n";
        Files.writeString(runDir.resolve("overlay.yml"), overlay);
        Files.writeString(runDir.resolve("nudge.md"), nudge(kind.nudge(), kind.expect(), ide, project.toString()));
    }

    /// A nudge template with its IDE part (or none), its envelope instructions and the project filled in. `xr template subagent` uses it too.
    public static String nudge(String templateName, xr.envelope.Envelope.Expect expect, boolean ide, String project) throws IOException {
        var template = resource(templateName);
        // A template marks where the IDE part goes with {{IDE}}; without IDE tools the marker is dropped.
        var ideText = ide ? resource("nudge-ide.md").stripTrailing() : "";
        var nudge = template.replace("{{IDE}}", ideText).replace("{{ENVELOPE}}", envelopeNudge(expect)).replaceAll("\n{3,}", "\n\n").stripTrailing() + "\n";
        return nudge.replace("{{PROJECT}}", project);
    }

    /// The envelope instructions every nudge ends with (nudge-envelope.md), with the done payload of this kind of turn.
    static String envelopeNudge(xr.envelope.Envelope.Expect expect) throws IOException {
        var template = resource("nudge-envelope.md").stripTrailing();
        return switch (expect) {
            case VERDICT -> template
                    .replace("{{EXAMPLE}}", "{\"status\": \"done\", \"summary\": \"...\", \"verdict\": {\"verdict\": \"REVISE\", \"summary\": \"one sentence\", \"findings\": [...]}, "
                            + "\"questions\": null, \"blocked\": null, \"report\": null}")
                    .replace("{{DONE}}", "`verdict` holds the verdict described above. A verdict of BLOCKED (the work needs a decision from the user) goes in a done envelope; status `blocked` is for when you cannot work at all.")
                    .replace("{{FAILED}}", "");
            case REPORT -> template
                    .replace("{{EXAMPLE}}", "{\"status\": \"done\", \"summary\": \"...\", \"verdict\": null, \"questions\": null, \"blocked\": null, "
                            + "\"report\": {\"files_modified\": [\"src/A.java\"], \"report_path\": null}}")
                    .replace("{{DONE}}", "`report.files_modified` lists every file you changed; `report_path` names a file with a longer report, or is null.")
                    .replace("{{FAILED}}", " `report` may list the files you changed before you stopped.");
        };
    }

    /// A new run directory named by the time. Two runs started in the same second get a numeric suffix, never the same directory.
    public static Path newRunDir(Path state) throws IOException {
        var stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        var runs = state.resolve("runs");
        Files.createDirectories(runs);
        for (int i = 1; ; i++) {
            try {
                return Files.createDirectory(runs.resolve(i == 1 ? stamp : stamp + "-" + i));
            } catch (java.nio.file.FileAlreadyExistsException taken) {
                // the next suffix
            }
        }
    }
}
