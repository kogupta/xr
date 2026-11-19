package xr.friction;

import xr.state.History;
import xr.state.ReviewId;
import xr.state.StateLog;
import xr.state.TurnNo;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/// `friction.jsonl` beside an event log: appended under the event log's lock ([StateLog#transaction]), read without it. Recording is best effort: [#record] swallows every failure, so friction never changes what the command that produced it does or exits with.
public record FrictionLog(StateLog state) {
    public static FrictionLog of(StateLog state) {
        return new FrictionLog(state);
    }

    public Path file() {
        return state.file().resolveSibling("friction.jsonl");
    }

    /// The events of the log in order and how many lines did not read.
    public record Read(List<Friction> events, int skipped) {
        public List<Friction.Occurred> occurrences() {
            return events.stream().filter(e -> e instanceof Friction.Occurred).map(Friction.Occurred.class::cast).toList();
        }

        public List<Friction.Resolved> resolutions() {
            return events.stream().filter(e -> e instanceof Friction.Resolved).map(Friction.Resolved.class::cast).toList();
        }
    }

    public Read read() throws IOException {
        var out = new ArrayList<Friction>();
        var skipped = 0;
        for (var line : StateLog.completeLines(file())) {
            if (line.isBlank()) continue;
            try {
                out.add(Friction.parse(line));
            } catch (RuntimeException e) {
                skipped++;
            }
        }
        return new Read(List.copyOf(out), skipped);
    }

    /// Appends `o` unless its kind is turn-scoped and that session turn already has one of the kind. Never throws.
    public void record(Friction.Occurred o) {
        record(o, r -> false);
    }

    /// Appends `o` unless [#record(Friction.Occurred)] would not, or `covered` holds for the log as read under the lock. Never throws; true when it appended.
    public boolean record(Friction.Occurred o, Predicate<Read> covered) {
        try {
            return state.transaction(tx -> {
                var now = read();
                if (o.kind().scope == FrictionKind.Scope.TURN && o.session().isPresent() && now.occurrences().stream().anyMatch(x -> x.kind() == o.kind()
                        && x.session().equals(o.session()) && x.turn().equals(o.turn()))) {
                    return false;
                }
                if (covered.test(now)) return false;
                tx.appendLine(file(), Friction.render(o));
                return true;
            });
        } catch (Exception | StackOverflowError e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }

    /// Records a resolution; unlike an occurrence, a failure here is the command's own.
    public void resolve(Friction.Resolved r) throws IOException, InterruptedException {
        state.transaction(tx -> {
            tx.appendLine(file(), Friction.render(r));
            return null;
        });
    }

    /// An occurrence xr itself observed in session `id`, with the session's harness and model and this process's orchestrator.
    public static Friction.Occurred about(History h, ReviewId id, Optional<TurnNo> turn, FrictionKind kind, String detail) {
        var opening = h.opening(id);
        return Friction.Occurred.of(Instant.now(), kind, Friction.Source.XR, opening.map(o -> o.kind().harness().name()), opening.map(xr.state.Event.Opening::model),
                Optional.of(id), turn, orchestrator(), detail);
    }

    /// Best effort: [#about] and [#record] together, for observers that hold a history.
    public void observed(History h, ReviewId id, Optional<TurnNo> turn, FrictionKind kind, String detail) {
        try {
            record(about(h, id, turn, kind, detail));
        } catch (RuntimeException e) {
            // never in the way of the observer
        }
    }

    /// The orchestrator running this xr: CLAUDE_CODE_SESSION_ID, else XR_OWNER.
    public static Optional<String> orchestrator() {
        return Optional.ofNullable(System.getenv("CLAUDE_CODE_SESSION_ID")).map(String::strip).filter(s -> !s.isEmpty())
                .or(() -> Optional.ofNullable(System.getenv("XR_OWNER")).map(String::strip).filter(s -> !s.isEmpty()));
    }
}
