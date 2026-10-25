package xr;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/// One session and its turns: a review, impl or plan session in omp, codex or claude, or a chore in agy. `session` is the harness's session id, known after the first turn ends.
record Review(String id, Kind kind, String model, Path project, List<Path> addDirs, String title, Path runDir, Optional<String> session,
              List<Turn> turns) {
    boolean running() {
        return !turns.isEmpty() && turns.getLast().status() == Turn.Status.RUNNING;
    }

    /// The CLI that runs this session.
    Harness harness() {
        return kind.harness();
    }

    Review withKind(Kind k) {
        return new Review(id, k, model, project, addDirs, title, runDir, session, turns);
    }

    Review withAddDirs(List<Path> dirs) {
        return new Review(id, kind, model, project, List.copyOf(dirs), title, runDir, session, turns);
    }

    Review withSession(String s) {
        return new Review(id, kind, model, project, addDirs, title, runDir, Optional.of(s), turns);
    }
}
