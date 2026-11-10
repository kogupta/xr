package xr.session;

import xr.chore.Chore;
import xr.cli.ExitCode;
import xr.cli.UserError;
import xr.harness.Agy;
import xr.ide.Ide;
import xr.plan.Disposition;
import xr.state.Event;
import xr.state.SessionId;

import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

import static xr.cli.Env.resource;
import static xr.plan.PlanRounds.planRound;
import static xr.plan.PlanRounds.reviewRound;
import static xr.session.Reviews.STATE;

/// Runs one turn of a session in its harness: the launch lock, the run directory, the process and its time limit.
public final class Runner {
    private Runner() {}

    /// Extra time after a turn's `--max-time` before xr kills it: omp and agy stop themselves at max-time, codex and claude have no such flag. XR_KILL_GRACE_S (tests) replaces it.
    static final Duration KILL_GRACE = Optional.ofNullable(System.getenv("XR_KILL_GRACE_S")).map(s -> Duration.ofSeconds(Long.parseLong(s)))
            .orElse(Duration.ofMinutes(2));

    /// Owner rule: never more than one omp session at a time, across all reviews; likewise one agy session (agy's terms ask for human-paced use). An omp session and an agy chore may run side by side.
    static void ensureNoneRunning(Review review) throws IOException {
        var running = Reviews.all().values().stream()
                .filter(r -> r.running() && r.harness().id() == review.harness().id())
                .map(r -> r.id().value()).toList();
        if (!running.isEmpty()) {
            throw new UserError("another " + review.harness().name() + " session is running (" + String.join(", ", running)
                    + "); only one at a time. Wait for it to finish (xr status <id>).");
        }
    }

    /// Exclusive lock on STATE/<harness>.lock, held across processes: the check in [#ensureNoneRunning] and the start event must not interleave with another xr call from a different caller. The caller closes `lock.channel()` to release it.
    static FileLock launchLock(String harness) throws IOException {
        Files.createDirectories(STATE);
        var channel = FileChannel.open(STATE.resolve(harness + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        var lock = channel.tryLock();
        if (lock == null) {
            channel.close();
            throw new UserError("another xr launch on " + harness + " is starting; retry in a moment");
        }
        return lock;
    }

    /// `dispositions` are the answers to the open findings of a plan round; they are recorded with the turn's start.
    public static int runTurn(TurnSpec turn, List<Disposition> dispositions) throws IOException, InterruptedException {
        var review = turn.review();
        var n = turn.n();
        var runDir = review.runDir();
        var log = runDir.resolve("turn-" + n + ".jsonl");
        var harness = review.harness();
        var nav = turn instanceof TurnSpec.Agent a ? a.nav() : Ide.Nav.NONE;
        var lock = launchLock(harness.name());
        Process proc;
        String planSha = null;
        try {
            ensureNoneRunning(review);
            if (review.kind() instanceof Kind.Plan p) planSha = Chore.sha256(Files.readAllBytes(p.spec().path()));
            // Every turn's prompt is kept as a file, so the run's whole prompt history can be read or handed to another tool.
            Files.writeString(runDir.resolve("turn-" + n + "-message.md"), turn.message());
            writeRunConfig(runDir, review.project(), review.kind(), nav.ide()); // every turn gets the current nudge and overlay
            var cmd = switch (turn) {
                case TurnSpec.Agent a -> a.kind().harness().command(a);
                case TurnSpec.Chore c -> new Agy().command(c);
            };

            var pb = new ProcessBuilder(cmd)
                    .directory(review.project().toFile())
                    .redirectInput(Redirect.from(Path.of("/dev/null").toFile())) // omp reads piped stdin as the prompt otherwise
                    .redirectOutput(log.toFile())
                    .redirectError(runDir.resolve("turn-" + n + ".err").toFile());
            harness.env(pb.environment(), nav, turn);

            if ("1".equals(System.getenv("XR_DRY_RUN"))) {
                var hold = System.getenv("XR_DRY_RUN_HOLD_MS"); // test hook: keep the launch lock while a concurrent xr call runs
                if (hold != null) Thread.sleep(Long.parseLong(hold));
                cmd.forEach(a -> IO.println("argv: " + a));
                IO.println("cwd: " + review.project());
                return 0;
            }
            proc = pb.start();
            Event.TurnSettings settings = switch (turn) {
                case TurnSpec.Agent a -> new Event.TurnSettings.Agent(a.thinking(), a.kind().ide());
                case TurnSpec.Chore c -> new Event.TurnSettings.Chore();
            };
            var opening = n.isFirst()
                    ? Optional.of(new Event.Opening(review.kind(), review.model(), review.project(), review.title(), runDir)) : Optional.<Event.Opening>empty();
            // With the pid's start time, a later process that reuses the pid is not taken for this turn (see Turn#status).
            Reviews.append(new Event.Start(review.id(), n, Instant.now(), proc.pid(), proc.info().startInstant(), log, Optional.of(review.addDirs()), settings,
                    opening));
            if (!dispositions.isEmpty()) Reviews.append(new Event.Dispositions(review.id(), n, dispositions));
        } finally {
            lock.channel().close(); // releases the launch lock
        }
        System.err.printf("xr: %s %s turn %d running (pid %d, log %s)%n", review.kind().key(), review.id(), n.value(), proc.pid(), log);

        var limit = turn.maxTime().plus(KILL_GRACE);
        int exit;
        if (proc.waitFor(limit.toSeconds(), java.util.concurrent.TimeUnit.SECONDS)) {
            exit = proc.exitValue();
        } else {
            proc.descendants().forEach(ProcessHandle::destroyForcibly);
            proc.destroyForcibly();
            proc.waitFor();
            exit = ExitCode.TIMED_OUT.code;
            System.err.printf("xr: %s %s turn %d killed after %ds (--max-time %s plus %ds grace)%n", review.kind().key(), review.id(), n.value(),
                    limit.toSeconds(), turn.maxTimeArg(), KILL_GRACE.toSeconds());
        }
        var events = harness.parse(runDir, n.value());
        Reviews.append(new Event.End(review.id(), n, Instant.now(), exit, events.sessionId().map(SessionId::new)));

        System.out.printf("%s %s turn %d exit=%d tools=%d%s%n%n", review.kind().key(), review.id(), n.value(), exit, events.toolCalls().size(),
                nav.ide() ? "  nav: " + navMix(events.toolCalls()) : "");
        var text = events.finalText();
        IO.println(text.isBlank() ? "(no assistant text; see " + runDir.resolve("turn-" + n + ".err") + ")" : text);
        return switch (review.kind()) {
            case Kind.Plan p -> planRound(review, p.spec(), n, exit, events, planSha);
            case Kind.Review r -> reviewRound(review, n, exit, events);
            case Kind.Agent a -> exit;
            case Kind.Chore c -> {
                // The chore's own report is not trusted: xr checks the tree and runs the acceptance command itself.
                var verdict = Chore.verify(review.project(), runDir, n.value());
                IO.println();
                IO.println(verdict.report());
                yield exit == 0 && verdict.passed() ? ExitCode.OK.code : ExitCode.FAILED.code;
            }
        };
    }

    /// Semantic (IDE symbol graph) vs text-search calls, so drift towards grep shows up after every turn.
    public static String navMix(List<String> tools) {
        // Facade tools are labelled mcp__idea_facade4j_<tool> (see toolLabel).
        long semantic = tools.stream().filter(t -> t.contains("facade4j_symbol") || t.contains("facade4j_find")).count();
        long text = tools.stream().filter(t -> t.contains("facade4j_search_text") || t.equals("grep") || t.equals("glob")).count();
        return "semantic=" + semantic + " text=" + text + (text > 2 * Math.max(1, semantic) ? "  (text-heavy)" : "");
    }

    static void writeRunConfig(Path runDir, Path project, Kind kind, boolean ide) throws IOException {
        // omp's default MCP startup window (250ms) is shorter than the facade's cold start.
        Files.writeString(runDir.resolve("overlay.yml"), "mcp:\n  startupTimeoutMs: 15000\n");
        var template = resource(kind.nudge());
        // A template marks where the IDE part goes with {{IDE}}; without IDE tools the marker is dropped.
        var ideText = ide ? resource("nudge-ide.md").stripTrailing() : "";
        var nudge = template.replace("{{IDE}}", ideText).replace("{{ENVELOPE}}", envelopeNudge(kind.expect())).replaceAll("\n{3,}", "\n\n").stripTrailing() + "\n";
        Files.writeString(runDir.resolve("nudge.md"), nudge.replace("{{PROJECT}}", project.toString()));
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

    /// A new run directory named by the time. Two runs started in the same second (on different harnesses, which lock separately) get a numeric suffix, never the same directory.
    public static Path newRunDir() throws IOException {
        var stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        var runs = STATE.resolve("runs");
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
