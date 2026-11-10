package xr.session;

import xr.chore.Chore;
import xr.cli.ExitCode;
import xr.cli.UserError;
import xr.friction.FrictionKind;
import xr.friction.FrictionLog;
import xr.state.Event;
import xr.state.ReviewId;
import xr.state.StateLog;
import xr.state.TurnNo;

import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/// `xr run-turn <id> <n>`, the main process of a turn's unit: it loads the spec the `launch` event names, starts the harness, kills it at max-time plus grace, records `harness-exit` as soon as the harness has ended, then post-processes ([PostProcess]) and records the verdict and the terminal `end` in one transaction, and exits 0 so its unit is unloaded. The unit's own stdout and stderr go to journald.
public final class Supervisor {
    private Supervisor() {}

    public static int run(StateLog log, ReviewId id, TurnNo n) throws IOException, InterruptedException {
        var history = log.readQuietly();
        var review = history.find(id);
        var turn = review.turns().stream().filter(t -> t.n().equals(n)).findFirst().orElseThrow(() -> new UserError("no turn " + n + " in " + id));
        var launch = turn.launch().orElseThrow(() -> new UserError("turn " + n + " of " + id + " is a legacy turn; run-turn runs launched turns only"));
        var bytes = Files.readAllBytes(launch.spec());
        if (!Chore.sha256(bytes).equals(launch.specSha256())) {
            System.err.println("xr: " + launch.spec() + " does not match the sha-256 its launch recorded; refusing to run it");
            FrictionLog.of(log).observed(history, id, Optional.of(n), FrictionKind.INTERNAL_ERROR, "run-turn: the spec does not match the sha-256 its launch recorded");
            return ExitCode.INTERNAL_ERROR.code;
        }
        var spec = TurnFile.parse(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
        var turnSpec = spec.turnSpec(review, n, Files.readString(spec.message()));
        var runDir = review.runDir();
        var turnLog = runDir.resolve("turn-" + n + ".jsonl");

        var proc = log.transaction(tx -> {
            var now = tx.history().find(id).turns().stream().filter(t -> t.n().equals(n)).findFirst().orElseThrow();
            if (now.phase() != Turn.Phase.LAUNCHED) {
                throw new UserError("turn " + n + " of " + id + " is " + now.stateKey() + "; run-turn starts only a launched turn");
            }
            var pb = new ProcessBuilder(spec.argv()).directory(spec.project().toFile())
                    .redirectInput(Redirect.from(Path.of("/dev/null").toFile())) // omp reads piped stdin as the prompt otherwise
                    .redirectOutput(turnLog.toFile())
                    .redirectError(runDir.resolve("turn-" + n + ".err").toFile());
            review.harness().env(pb.environment(), spec.nav(), turnSpec);
            var p = pb.start();
            var invocation = System.getenv("INVOCATION_ID");
            tx.append(new Event.Started(id, n, Instant.now(), p.pid(), invocation == null || invocation.isBlank() ? "-" : invocation, turnLog));
            return p;
        });
        System.out.printf("xr: %s %s turn %d running (pid %d, log %s)%n", review.kind().key(), id, n.value(), proc.pid(), turnLog);

        var limit = spec.maxTime().plus(Runner.KILL_GRACE);
        int exit;
        var killed = false;
        if (proc.waitFor(limit.toSeconds(), TimeUnit.SECONDS)) {
            exit = proc.exitValue();
        } else {
            proc.descendants().forEach(ProcessHandle::destroyForcibly);
            proc.destroyForcibly();
            proc.waitFor();
            exit = ExitCode.TIMED_OUT.code;
            killed = true;
            System.out.printf("xr: %s turn %d killed after %ds (--max-time %ds plus %ds grace)%n", id, n.value(), limit.toSeconds(), spec.maxTime().toSeconds(),
                    Runner.KILL_GRACE.toSeconds());
        }
        var harnessExit = new Event.HarnessExit(id, n, Instant.now(), exit, killed);
        log.transaction(tx -> {
            if (current(tx.history(), id, n).progress().accept(harnessExit).isPresent()) tx.append(harnessExit);
            return null;
        });
        halt("after-harness-exit");

        var finish = PostProcess.finish(review, n, spec, exit, killed);
        halt("before-end");
        var recorded = log.transaction(tx -> {
            var events = finish.events(review, n, false);
            if (current(tx.history(), id, n).progress().accept(events.getLast()).isEmpty()) return false;
            tx.append(events);
            var fr = finish.friction(review, Optional.of(spec.maxTime()));
            if (fr.isPresent()) FrictionLog.of(log).observed(tx.history(), id, Optional.of(n), fr.get().kind(), fr.get().detail());
            return true;
        });
        System.out.printf("xr: %s turn %d %s (harness exit %d)%n", id, n.value(), recorded ? finish.status().key() : "was already terminal; end not recorded", exit);
        finish.verifyReport().ifPresent(System.out::println);
        return ExitCode.OK.code;
    }

    static Turn current(xr.state.History h, ReviewId id, TurnNo n) {
        return h.find(id).turns().stream().filter(t -> t.n().equals(n)).findFirst().orElseThrow();
    }

    /// Test hook: `XR_TEST_HALT_AT=<point>` stops the JVM at once (no shutdown hooks, as a SIGKILL would), honoured only with XR_FAKE_HARNESS=1. Points: after-harness-exit and before-end here; after-spec, after-message and after-launch in the launcher.
    static void halt(String point) {
        if ("1".equals(System.getenv("XR_FAKE_HARNESS")) && point.equals(System.getenv("XR_TEST_HALT_AT"))) {
            System.err.println("xr: test halt at " + point);
            Runtime.getRuntime().halt(137);
        }
    }
}
