package xr.session;

import xr.friction.Friction;
import xr.friction.FrictionKind;
import xr.friction.FrictionLog;
import xr.state.Event;
import xr.state.History;
import xr.state.ReviewId;
import xr.state.StateLog;
import xr.state.TurnNo;
import xr.unit.Units;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.BiPredicate;

/// Records `lost` for turns whose unit is gone. The supervisor appends `end` while its unit is still active, so a unit that is no longer active and a log with no `end` means the supervisor died (killed, OOM, `RuntimeMaxSec`) or the launcher died between `launch` and `systemd-run`. The first observer that sees this (a launcher, `xr wait`, `xr cancel`, `xr recover`) appends `lost` inside a transaction after re-reading the log and re-querying the unit, then resets the unit when it failed.
public final class Observer {
    private Observer() {}

    record Open(ReviewId id, TurnNo turn, String unit) {}

    /// Every open unit turn that `which` (session, turn) selects.
    static List<Open> open(History h, BiPredicate<ReviewId, TurnNo> which) {
        var out = new ArrayList<Open>();
        for (var r : h.reviews().values()) {
            for (var t : r.turns()) {
                if (t.unit().isPresent() && !t.phase().terminal() && which.test(r.id(), t.n())) out.add(new Open(r.id(), t.n(), t.unit().get()));
            }
        }
        return out;
    }

    /// Checks the units of the selected open turns without the lock and, only when one is gone, records `lost` for each turn still open with its unit still gone under the lock. Returns the events recorded.
    public static List<Event.Lost> sweep(StateLog log, Units units, BiPredicate<ReviewId, TurnNo> which) throws IOException, InterruptedException {
        var candidates = open(log.readQuietly(), which);
        if (candidates.isEmpty()) return List.of();
        var first = units.show(candidates.stream().map(Open::unit).toList());
        if (candidates.stream().allMatch(c -> first.getOrDefault(c.unit(), Units.Status.notFound(c.unit())).alive())) return List.of();
        var gone = new LinkedHashMap<String, Units.Status>();
        var recorded = log.transaction(tx -> {
            var again = open(tx.history(), which);
            if (again.isEmpty()) return List.<Event.Lost>of();
            var now = units.show(again.stream().map(Open::unit).toList());
            var lost = new ArrayList<Event.Lost>();
            for (var c : again) {
                var s = now.getOrDefault(c.unit(), Units.Status.notFound(c.unit()));
                if (s.alive()) continue;
                gone.put(c.unit(), s);
                var known = !s.loadState().equals("not-found");
                lost.add(new Event.Lost(c.id(), c.turn(), Instant.now(), known ? Optional.of(s.result()) : Optional.empty(),
                        known ? Optional.of(s.execMainStatus()) : Optional.empty()));
            }
            tx.append(lost);
            var h = lost.isEmpty() ? null : tx.history();
            for (var l : lost) {
                var detail = Friction.a(h.find(l.id()).kind().key()) + " turn's unit stopped with no end" + l.result().map(r -> " (result " + r + l.execMainStatus().map(st -> ", status " + st).orElse("") + ")").orElse(" (unit not found)");
                FrictionLog.of(log).observed(h, l.id(), Optional.of(l.turn()), FrictionKind.LOST, detail);
            }
            return List.copyOf(lost);
        });
        for (var s : gone.values()) {
            if (s.failed()) units.resetFailed(s.unit());
        }
        return recorded;
    }

    /// Every open unit turn.
    public static List<Event.Lost> sweepAll(StateLog log, Units units) throws IOException, InterruptedException {
        return sweep(log, units, (id, n) -> true);
    }
}
