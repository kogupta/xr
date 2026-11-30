package xr.session;

import xr.harness.Harness;
import xr.state.ReviewId;
import xr.state.SessionId;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/// One session and its turns: a review, impl or plan session in omp, codex, claude or zcode, or an impl session or chore in agy. `session` is the harness's session id, known after the first turn ends. [xr.state.History] folds it from the event log.
public record Review(ReviewId id, Kind kind, String model, Path project, List<Path> addDirs, String title, Path runDir, Optional<SessionId> session,
                     List<Turn> turns) {
    /// The latest turn, which every launch waits for: a session runs one turn at a time.
    public Turn latest() {
        return turns.getLast();
    }

    /// The CLI that runs this session.
    public Harness harness() {
        return kind.harness();
    }

    public Review withKind(Kind k) {
        return new Review(id, k, model, project, addDirs, title, runDir, session, turns);
    }

    public Review withAddDirs(List<Path> dirs) {
        return new Review(id, kind, model, project, List.copyOf(dirs), title, runDir, session, turns);
    }

    public Review withSession(SessionId s) {
        return new Review(id, kind, model, project, addDirs, title, runDir, Optional.of(s), turns);
    }

    /// The number the next turn gets.
    public xr.state.TurnNo nextTurn() {
        return turns.isEmpty() ? xr.state.TurnNo.FIRST : turns.getLast().n().next();
    }
}
