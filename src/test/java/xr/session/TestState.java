package xr.session;

import xr.harness.Fake;
import xr.harness.HarnessName;
import xr.ide.Ide;
import xr.model.Effort;
import xr.state.Event;
import xr.state.History;
import xr.state.ReviewId;
import xr.state.SessionId;
import xr.state.StateLog;
import xr.state.TurnNo;
import xr.state.TurnStatus;
import xr.unit.FakeUnits;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/// A state directory in a temporary directory with an in-memory user manager, for in-process tests of launches, slots, the breaker and wait. Sessions are impl sessions in the fake harness; nothing runs.
final class TestState {
    final Path state;
    final Path config;
    final Path project;
    final StateLog log;
    final FakeUnits units = new FakeUnits();
    final Launcher launcher;

    TestState(Path dir) throws IOException {
        state = dir.resolve("state/xr");
        config = Files.createDirectories(dir.resolve("config"));
        project = Files.createDirectories(dir.resolve("proj"));
        log = StateLog.in(state);
        launcher = new Launcher(log, units, config);
    }

    History history() throws IOException {
        return log.readQuietly();
    }

    Launcher.Request startRequest(Optional<Event.Idem> idem) {
        return new Launcher.Request(Optional.empty(), HarnessName.FAKE, idem, false, h -> {
            var runDir = Runner.newRunDir(state);
            Files.writeString(runDir.resolve("brief.md"), "brief");
            var kind = new Kind.Impl(new Fake(), Ide.OFF);
            var review = new Review(ReviewId.of(runDir.getFileName().toString()), kind, "/script.json", project, List.of(), "t", runDir, Optional.empty(),
                    new ArrayList<>());
            return new Launcher.Prepared(new TurnSpec.Agent(review, kind, TurnNo.FIRST, "brief", Effort.LOW, Duration.ofMinutes(5), Ide.Nav.NONE), List.of(),
                    List.of());
        });
    }

    Launcher.Receipt start() throws IOException, InterruptedException {
        return launcher.launch(startRequest(Optional.empty())).orElseThrow();
    }

    Launcher.Request askRequest(ReviewId id, Optional<Event.Idem> idem, boolean resetBreaker, List<Event> before) {
        return new Launcher.Request(Optional.of(id), HarnessName.FAKE, idem, resetBreaker, h -> {
            var review = h.find(id);
            var kind = (Kind.Agent) review.kind();
            return new Launcher.Prepared(new TurnSpec.Agent(review, kind, review.nextTurn(), "go on", Effort.LOW, Duration.ofMinutes(5), Ide.Nav.NONE), before,
                    List.of());
        });
    }

    Launcher.Receipt ask(ReviewId id) throws IOException, InterruptedException {
        return launcher.launch(askRequest(id, Optional.empty(), false, List.of())).orElseThrow();
    }

    /// The supervisor's end of a turn: harness exit 0 (or 1 for failure statuses), session `s1`.
    void end(ReviewId id, TurnNo n, TurnStatus status) throws IOException, InterruptedException {
        end(id, n, status, Optional.empty());
    }

    void end(ReviewId id, TurnNo n, TurnStatus status, Optional<Path> envelope) throws IOException, InterruptedException {
        var exit = status == TurnStatus.HARNESS_FAILED ? 1 : 0;
        log.transaction(tx -> {
            tx.append(new Event.End(id, n, Instant.now(), exit, Optional.of(new SessionId("s1")), Optional.of(status), envelope, false));
            return null;
        });
    }
}
