package xr.friction;

import xr.plan.Calibration;
import xr.session.Runner;
import xr.session.Turn;
import xr.state.Event;
import xr.state.History;
import xr.state.ReviewId;
import xr.state.TurnStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/// `xr health`: the friction of a window (7 days by default) against the window before it, grouped by fingerprint, kind and harness, with the reviewer table of `xr calib`.
///
/// A fingerprint with a recorded resolution (`xr friction resolve`) is hidden unless it occurred after the resolution, which makes it regressed. `alert` names the fingerprints the session-start band points at: unresolved with at least [#ALERT] occurrences in the window, or regressed.
public record Health(Instant now, Duration window, List<Item> items, Map<String, Count> byKind, Map<String, Count> byHarness, Count total, int hidden,
                     Map<Calibration.Reviewer, Calibration.Row> reviewers) {
    /// Occurrences of one fingerprint in a window that make the band speak.
    public static final int ALERT = 3;

    /// Questions left without `xr reply` this long count as `unanswered-question`; XR_UNANSWERED_S changes it.
    public static final Duration UNANSWERED = Runner.seconds("XR_UNANSWERED_S").orElse(Duration.ofHours(1));

    /// Shown in the text form; the JSON form has up to [#ITEMS_JSON].
    static final int ITEMS_TEXT = 10;
    static final int ITEMS_JSON = 50;
    static final int SESSIONS = 5;

    /// The occurrences of a window and of the window before it.
    public record Count(int current, int previous) {
        Count plus(boolean inCurrent) {
            return inCurrent ? new Count(current + 1, previous) : new Count(current, previous + 1);
        }

        public String trend() {
            if (previous == 0) return current == 0 ? "flat" : "new";
            return current > previous ? "up" : current < previous ? "down" : "flat";
        }

        static final Count ZERO = new Count(0, 0);
    }

    /// One fingerprint: its counts, the harnesses it occurred in, its latest occurrence, the sessions it came from (latest first), its resolution and whether it occurred after that.
    public record Item(String fingerprint, FrictionKind kind, Count count, Set<String> harnesses, Friction.Occurred example, List<ReviewId> sessions,
                       Optional<Friction.Resolved> resolved, int sinceResolved) {
        public boolean regressed() {
            return resolved.isPresent() && sinceResolved > 0;
        }

        public boolean alert() {
            return regressed() || resolved.isEmpty() && count.current() >= ALERT;
        }
    }

    public static Health of(History h, FrictionLog.Read log, Instant now, Duration window) {
        var all = new ArrayList<>(log.occurrences());
        all.addAll(unanswered(h, now));
        var from = now.minus(window);
        var before = from.minus(window);
        var resolved = new LinkedHashMap<String, Friction.Resolved>();
        for (var r : log.resolutions()) resolved.merge(r.fingerprint(), r, (a, b) -> b.ts().isAfter(a.ts()) ? b : a);

        var groups = new LinkedHashMap<String, List<Friction.Occurred>>();
        var byKind = new TreeMap<String, Count>();
        var byHarness = new TreeMap<String, Count>();
        var total = Count.ZERO;
        for (var o : all) {
            if (o.ts().isBefore(before) || o.ts().isAfter(now)) continue;
            var current = !o.ts().isBefore(from);
            byKind.merge(o.kind().key(), Count.ZERO.plus(current), Health::sum);
            byHarness.merge(o.harness().orElse("-"), Count.ZERO.plus(current), Health::sum);
            total = total.plus(current);
            groups.computeIfAbsent(o.fingerprint(), k -> new ArrayList<>()).add(o);
        }
        var items = new ArrayList<Item>();
        var hidden = 0;
        for (var e : groups.entrySet()) {
            var os = e.getValue().stream().sorted(Comparator.comparing(Friction.Occurred::ts)).toList();
            var count = Count.ZERO;
            var harnesses = new java.util.TreeSet<String>();
            for (var o : os) {
                var current = !o.ts().isBefore(from);
                count = count.plus(current);
                if (current) o.harness().ifPresent(harnesses::add);
            }
            var r = Optional.ofNullable(resolved.get(e.getKey()));
            var since = r.map(res -> (int) os.stream().filter(o -> o.ts().isAfter(res.ts())).count()).orElse(0);
            if (r.isPresent() && since == 0 || count.current() == 0 && since == 0) {
                if (r.isPresent()) hidden++;
                continue;
            }
            var sessions = new LinkedHashSet<ReviewId>();
            for (var o : os.reversed()) {
                if (o.ts().isBefore(from)) continue;
                o.session().ifPresent(sessions::add);
            }
            items.add(new Item(e.getKey(), os.getFirst().kind(), count, harnesses, os.getLast(), sessions.stream().limit(SESSIONS).toList(), r, since));
        }
        items.sort(Comparator.comparing(Item::regressed).reversed().thenComparing(i -> -i.count().current()).thenComparing(i -> i.example().ts(), Comparator.reverseOrder()));
        return new Health(now, window, List.copyOf(items), byKind, byHarness, total, hidden, Calibration.rows(h, Set.of()));
    }

    private static Count sum(Count a, Count b) {
        return new Count(a.current() + b.current(), a.previous() + b.previous());
    }

    /// Every turn that ended with questions and waited longer than [#UNANSWERED] for its answer: until its `xr reply`, else the launch of the session's next turn, else now. One occurrence each, at the end time plus the threshold, so a late answer does not take it out of the history. Computed on read, never recorded.
    static List<Friction.Occurred> unanswered(History h, Instant now) {
        var out = new ArrayList<Friction.Occurred>();
        for (var r : h.reviews().values()) {
            var turns = r.turns();
            for (int k = 0; k < turns.size(); k++) {
                var t = turns.get(k);
                if (!(t.origin() instanceof Turn.Origin.Unit) || t.end().isEmpty() || t.end().get().status() != TurnStatus.QUESTION) continue;
                var at = t.end().get().ts().plus(UNANSWERED);
                var next = k + 1 < turns.size() ? Optional.of(turns.get(k + 1).started()) : Optional.<Instant>empty();
                var answered = h.answer(r.id(), t.n()).map(Event.Answer::ts).or(() -> next).orElse(now);
                if (!answered.isAfter(at) || at.isAfter(now)) continue;
                out.add(unansweredAt(r, t, at));
            }
        }
        return out;
    }

    private static Friction.Occurred unansweredAt(xr.session.Review r, Turn t, Instant at) {
        return Friction.Occurred.of(at, FrictionKind.UNANSWERED_QUESTION, Friction.Source.XR, Optional.of(r.harness().name()), Optional.of(r.model()),
                Optional.of(r.id()), Optional.of(t.n()), r.turns().getFirst().launch().flatMap(Event.Launch::orchestrator),
                "the questions of " + Friction.a(r.kind().key()) + " turn were left without xr reply");
    }

    public List<String> alert() {
        return items.stream().filter(Item::alert).map(Item::fingerprint).toList();
    }

    public Map<String, Object> json() {
        var m = new LinkedHashMap<String, Object>();
        m.put("days", window.toDays());
        m.put("since", now.minus(window).toString());
        m.put("until", now.toString());
        m.put("total", count(total));
        m.put("byKind", byKind.entrySet().stream().map(e -> named("kind", e.getKey(), e.getValue())).toList());
        m.put("byHarness", byHarness.entrySet().stream().map(e -> named("harness", e.getKey(), e.getValue())).toList());
        m.put("items", items.stream().limit(ITEMS_JSON).map(Health::item).toList());
        m.put("hiddenResolved", hidden);
        m.put("alertThreshold", ALERT);
        m.put("alert", alert());
        m.put("reviewers", reviewers.entrySet().stream().sorted(Comparator.comparing(e -> -e.getValue().findings)).map(e -> reviewer(e.getKey(), e.getValue())).toList());
        return m;
    }

    private static Map<String, Object> count(Count c) {
        var m = new LinkedHashMap<String, Object>();
        m.put("current", c.current());
        m.put("previous", c.previous());
        m.put("trend", c.trend());
        return m;
    }

    private static Map<String, Object> named(String key, String name, Count c) {
        var m = new LinkedHashMap<String, Object>();
        m.put(key, name);
        m.putAll(count(c));
        return m;
    }

    private static Map<String, Object> item(Item i) {
        var m = new LinkedHashMap<String, Object>();
        m.put("fingerprint", i.fingerprint());
        m.put("kind", i.kind().key());
        m.putAll(count(i.count()));
        m.put("harnesses", List.copyOf(i.harnesses()));
        m.put("example", Friction.example(i.example()));
        m.put("sessions", i.sessions().stream().map(ReviewId::value).toList());
        m.put("resolved", i.resolved().map(r -> {
            var x = new LinkedHashMap<String, Object>();
            x.put("commit", r.commit());
            x.put("ts", r.ts().toString());
            return x;
        }).orElse(null));
        m.put("regressed", i.regressed());
        m.put("sinceResolved", i.sinceResolved());
        m.put("alert", i.alert());
        return m;
    }

    private static Map<String, Object> reviewer(Calibration.Reviewer r, Calibration.Row row) {
        var m = new LinkedHashMap<String, Object>();
        m.put("kind", r.kind());
        m.put("harness", r.harness());
        m.put("model", r.model());
        m.put("effort", r.effort());
        m.put("findings", row.findings);
        m.put("evidenceVerified", row.verified);
        m.put("evidenceChecked", row.checked);
        m.put("independentAccepted", row.independentAccepted);
        m.put("independentRejected", row.independentRejected);
        m.put("precision", row.precision().isPresent() ? row.precision().getAsDouble() : null);
        return m;
    }

    public void print() {
        var days = window.toDays();
        IO.println(String.format("xr health: the last %d day(s) (since %s): %d friction event(s), %d in the %d day(s) before (%s)", days,
                now.minus(window).toString().substring(0, 16).replace('T', ' '), total.current(), total.previous(), days, total.trend()));
        if (total.current() + total.previous() > 0) {
            table("kind", byKind);
            table("harness", byHarness);
        }
        IO.println();
        if (items.isEmpty()) {
            IO.println("no unresolved friction" + (hidden > 0 ? " (" + hidden + " resolved fingerprint(s) hidden)" : ""));
        } else {
            IO.println("top friction" + (hidden > 0 ? " (" + hidden + " resolved fingerprint(s) hidden)" : "") + ":");
            for (var i : items.stream().limit(ITEMS_TEXT).toList()) {
                var flag = i.regressed() ? "  REGRESSED after " + i.resolved().orElseThrow().commit() : i.alert() ? "  (alert)" : "";
                IO.println(String.format("  %-34s %3d now, %3d before (%s)  %s%s", i.fingerprint(), i.count().current(), i.count().previous(), i.count().trend(),
                        i.harnesses().isEmpty() ? "-" : String.join(",", i.harnesses()), flag));
                IO.println("      e.g. " + i.example().ts().toString().substring(0, 16).replace('T', ' ') + "  " + i.example().detail());
                if (!i.sessions().isEmpty()) IO.println("      sessions: " + String.join(" ", i.sessions().stream().map(ReviewId::value).toList()));
            }
            if (items.size() > ITEMS_TEXT) IO.println("  and " + (items.size() - ITEMS_TEXT) + " more (xr health --json)");
            IO.println("  a fix: xr friction resolve <fingerprint> --commit <sha>; /xr-improve picks the top item");
        }
        IO.println();
        IO.println("reviewers (xr calib):");
        IO.println(String.format("  %-7s %-11s %-34s %-7s %8s %9s %10s %6s", "kind", "harness", "model", "effort", "findings", "evidence", "indep a/r", "prec"));
        reviewers.entrySet().stream().sorted(Comparator.comparing(e -> -e.getValue().findings)).limit(ITEMS_TEXT).forEach(e -> {
            var r = e.getKey();
            var row = e.getValue();
            IO.println(String.format("  %-7s %-11s %-34s %-7s %8d %9s %10s %6s", r.kind(), r.harness(), r.model(), r.effort(), row.findings,
                    row.checked == 0 ? "-" : row.verified + "/" + row.checked, row.independentAccepted + "/" + row.independentRejected,
                    row.precision().isPresent() ? String.format("%.2f", row.precision().getAsDouble()) : "n<" + Calibration.MIN_LABELS));
        });
        if (reviewers.size() > ITEMS_TEXT) IO.println("  and " + (reviewers.size() - ITEMS_TEXT) + " more (xr calib)");
    }

    private void table(String what, Map<String, Count> counts) {
        IO.println(String.format("  %-22s %5s %7s  %s", "by " + what, "now", "before", "trend"));
        counts.forEach((k, c) -> IO.println(String.format("  %-22s %5d %7d  %s", k, c.current(), c.previous(), c.trend())));
    }
}
