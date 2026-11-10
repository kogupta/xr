package xr.state;

import xr.cli.UserError;
import xr.plan.Finding;
import xr.plan.FindingId;
import xr.session.Kind;
import xr.session.Review;
import xr.session.Turn;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/// The event log as read: its events in order, the lines that were skipped and why, and the sessions folded from the events.
///
/// A line is skipped, never fatal, when it does not parse into events (see [EventCodec]) or an event does not fit the session it names: a later start or launch for a session with no turn-1 start or launch, a turn whose settings do not fit the session kind, a launch for a turn number the session already has, or a transition the turn state machine does not allow ([Turn.Progress#accept]). Skipped lines are counted and named in one warning (see [StateLog#read]), so a truncated last line or a hand edit does not stop every command.
public final class History {
    /// A line of the log that is not part of the history. `line` is 1-based.
    public record Skipped(int line, String reason) {}

    record Numbered(int line, Event event) {}

    private final List<Event> events;
    private final List<Skipped> skipped;
    private final Map<ReviewId, Review> reviews;
    private final Map<ReviewId, Event.Opening> openings = new LinkedHashMap<>();

    private History(List<Numbered> numbered, List<Skipped> parseSkips) {
        var skips = new ArrayList<>(parseSkips);
        var kept = new ArrayList<Event>();
        reviews = fold(numbered, skips, kept);
        events = List.copyOf(kept);
        skips.sort(java.util.Comparator.comparingInt(Skipped::line));
        skipped = List.copyOf(skips);
    }

    /// The lines of reviews.jsonl; blank lines are not events and not skips.
    public static History read(List<String> lines) {
        var numbered = new ArrayList<Numbered>();
        var skipped = new ArrayList<Skipped>();
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).isBlank()) continue;
            try {
                for (var e : EventCodec.parseLine(lines.get(i))) numbered.add(new Numbered(i + 1, e));
            } catch (RuntimeException e) {
                skipped.add(new Skipped(i + 1, String.valueOf(e.getMessage())));
            }
        }
        return new History(numbered, skipped);
    }

    public static History of(List<Event> events) {
        var numbered = new ArrayList<Numbered>();
        for (int i = 0; i < events.size(); i++) numbered.add(new Numbered(i + 1, events.get(i)));
        return new History(numbered, List.of());
    }

    public List<Event> events() {
        return events;
    }

    public List<Skipped> skipped() {
        return skipped;
    }

    /// Every session, in the order of its first start or launch.
    public Map<ReviewId, Review> reviews() {
        return Collections.unmodifiableMap(reviews);
    }

    /// The session `id`, or the most recent one when `id` is absent or `last`.
    public Review find(Optional<String> id) {
        if (reviews.isEmpty()) throw new UserError("no reviews yet");
        if (id.isEmpty() || id.get().equals("last")) return reviews.values().stream().reduce((a, b) -> b).orElseThrow();
        Review r;
        try {
            r = reviews.get(new ReviewId(id.get()));
        } catch (IllegalArgumentException bad) {
            r = null;
        }
        if (r == null) throw new UserError("no review " + id.get() + "; see `xr list`");
        return r;
    }

    public Review find(ReviewId id) {
        return find(Optional.of(id.value()));
    }

    /// The verdict events of one session, in order.
    public List<Event.Verdict> verdicts(ReviewId id) {
        return events.stream().filter(e -> e instanceof Event.Verdict v && v.id().equals(id)).map(Event.Verdict.class::cast).toList();
    }

    /// The verdict event of one turn.
    public Optional<Event.Verdict> verdict(ReviewId id, TurnNo turn) {
        return verdicts(id).stream().filter(v -> v.turn().equals(turn)).reduce((a, b) -> b);
    }

    /// The last verdict that is not malformed: the round whose findings are open.
    public Optional<Event.Verdict> lastValidVerdict(ReviewId id) {
        return verdicts(id).stream().filter(v -> v.valid().isPresent()).reduce((a, b) -> b);
    }

    /// The open findings of a session: those of the last valid verdict that no later `dispositions` event covers. After a question-and-answer exchange, the next `xr ask` answers only the findings not yet disposed.
    public List<FindingId> openFindings(ReviewId id) {
        var last = lastValidVerdict(id);
        if (last.isEmpty()) return List.of();
        var disposed = new HashSet<FindingId>();
        for (var e : events) {
            if (e instanceof Event.Dispositions d && d.id().equals(id) && d.turn().compareTo(last.get().turn()) > 0) {
                d.items().forEach(i -> disposed.add(i.id()));
            }
        }
        return last.get().findings().stream().map(Finding::id).filter(f -> !disposed.contains(f)).toList();
    }

    /// When a verdict was recorded: its own `ts`, or for an event written before verdicts had one, the end of its turn.
    public Optional<java.time.Instant> verdictTime(Event.Verdict v) {
        if (v.ts().isPresent()) return v.ts();
        return events.stream().filter(e -> e instanceof Event.End end && end.id().equals(v.id()) && end.turn().equals(v.turn()))
                .map(e -> ((Event.End) e).ts()).findFirst();
    }

    /// The turn-1 opening of a session.
    public Optional<Event.Opening> opening(ReviewId id) {
        return Optional.ofNullable(openings.get(id));
    }

    /// The answer events of a session's turn: at most one, since an answer closes that turn's questions.
    public Optional<Event.Answer> answer(ReviewId id, TurnNo turn) {
        return events.stream().filter(e -> e instanceof Event.Answer a && a.id().equals(id) && a.turn().equals(turn)).map(Event.Answer.class::cast).findFirst();
    }

    /// When the retry breaker of a session was last reset.
    public Optional<java.time.Instant> breakerReset(ReviewId id) {
        return events.stream().filter(e -> e instanceof Event.BreakerReset b && b.id().equals(id)).map(e -> ((Event.BreakerReset) e).ts()).reduce((a, b) -> b);
    }

    /// The launch that reserved an `--idem` key, if any.
    public Optional<Event.Launch> launchWithKey(String key) {
        return events.stream().filter(e -> e instanceof Event.Launch l && l.idem().map(i -> i.key().equals(key)).orElse(false))
                .map(Event.Launch.class::cast).findFirst();
    }

    private Map<ReviewId, Review> fold(List<Numbered> numbered, List<Skipped> skips, List<Event> kept) {
        var out = new LinkedHashMap<ReviewId, Review>();
        for (var n : numbered) {
            var ev = n.event();
            try {
                switch (ev) {
                    case Event.Start s -> {
                        var r = open(out, s.id(), s.turn(), s.opening(), "start");
                        r = withSettings(r, s.turn(), s.settings());
                        if (s.addDirs().isPresent()) r = r.withAddDirs(s.addDirs().get());
                        nextTurn(r, s.turn());
                        r.turns().add(new Turn(s.turn(), s.ts(), new Turn.Origin.Legacy(s.pid(), s.pidStart()), s.log(), s.settings().effort(), Turn.Progress.NONE));
                        out.put(s.id(), r);
                    }
                    case Event.Launch l -> {
                        var r = open(out, l.id(), l.turn(), l.opening(), "launch");
                        r = withSettings(r, l.turn(), l.settings());
                        r = r.withAddDirs(l.addDirs());
                        nextTurn(r, l.turn());
                        var log = r.runDir().resolve("turn-" + l.turn() + ".jsonl");
                        r.turns().add(new Turn(l.turn(), l.ts(), new Turn.Origin.Unit(l), log, l.settings().effort(), Turn.Progress.NONE));
                        out.put(l.id(), r);
                    }
                    case Event.End e -> {
                        // a legacy end of an unknown turn was never refused; keep reading it so
                        var r = out.get(e.id());
                        var turn = r == null ? Optional.<Turn>empty() : turn(r, e.turn());
                        if (turn.isPresent()) {
                            var t = turn.get();
                            if (t.origin() instanceof Turn.Origin.Legacy) {
                                replace(r, t.with(new Turn.Progress(t.progress().start(), t.progress().harnessExit(), t.progress().cancel(), Optional.of(e),
                                        t.progress().lost())));
                            } else {
                                advance(r, t, e);
                            }
                            if (e.session().isPresent() && r.session().isEmpty()) out.put(e.id(), r.withSession(e.session().get()));
                        }
                    }
                    case Event.Started s -> advance(out, s, s.turn());
                    case Event.HarnessExit x -> advance(out, x, x.turn());
                    case Event.Cancel c -> advance(out, c, c.turn());
                    case Event.Lost l -> advance(out, l, l.turn());
                    case Event.Answer a -> {
                        var r = known(out, a.id());
                        var asked = turn(r, a.turn()).orElseThrow(() -> new IllegalArgumentException("an answer to turn " + a.turn() + " of " + a.id() + ", which it does not have"));
                        if (!asked.end().map(x -> x.status() == TurnStatus.QUESTION).orElse(false)) {
                            throw new IllegalArgumentException("an answer to turn " + a.turn() + " of " + a.id() + ", which asked no question");
                        }
                        if (answer(kept, a.id(), a.turn())) throw new IllegalArgumentException("turn " + a.turn() + " of " + a.id() + " is already answered");
                    }
                    case Event.BreakerReset b -> known(out, b.id());
                    default -> { }
                }
            } catch (RuntimeException e) {
                skips.add(new Skipped(n.line(), e.getMessage()));
                continue;
            }
            kept.add(ev);
        }
        return out;
    }

    /// The session a start or launch belongs to; turn 1 opens it.
    private Review open(Map<ReviewId, Review> out, ReviewId id, TurnNo turn, Optional<Event.Opening> opening, String what) {
        var r = out.get(id);
        if (r == null && opening.isEmpty()) throw new IllegalArgumentException(what + " of turn " + turn + " for " + id + ", which has no turn-1 start");
        if (r != null && opening.isPresent()) throw new IllegalArgumentException(what + " of turn 1 for " + id + ", which is already open");
        if (r == null) {
            var o = opening.get();
            openings.put(id, o);
            r = new Review(id, o.kind(), o.model(), o.project(), List.of(), o.title(), o.runDir(), Optional.empty(), new ArrayList<>());
        }
        return r;
    }

    private static Review withSettings(Review r, TurnNo turn, Event.TurnSettings settings) {
        return r.withKind(switch (r.kind()) {
            case Kind.Chore c when settings instanceof Event.TurnSettings.Chore -> c;
            case Kind.Agent a when settings instanceof Event.TurnSettings.Agent(var thinking, var ide) -> a.withIde(ide);
            default -> throw new IllegalArgumentException("turn " + turn + " settings do not fit a " + r.kind().key() + " session");
        });
    }

    /// A launch takes the next turn number; legacy starts were never checked, so only a repeated number is refused.
    private static void nextTurn(Review r, TurnNo n) {
        if (r.turns().stream().anyMatch(t -> t.n().equals(n))) throw new IllegalArgumentException("turn " + n + " of " + r.id() + " is already started");
    }

    private static Review known(Map<ReviewId, Review> out, ReviewId id) {
        var r = out.get(id);
        if (r == null) throw new IllegalArgumentException("an event for " + id + ", which has no turn-1 start");
        return r;
    }

    private static Optional<Turn> turn(Review r, TurnNo n) {
        return r.turns().stream().filter(t -> t.n().equals(n)).findFirst();
    }

    private static void replace(Review r, Turn t) {
        r.turns().replaceAll(x -> x.n().equals(t.n()) ? t : x);
    }

    private static void advance(Map<ReviewId, Review> out, Event e, TurnNo n) {
        var r = known(out, e.id());
        var t = turn(r, n).orElseThrow(() -> new IllegalArgumentException("an event for turn " + n + " of " + e.id() + ", which it does not have"));
        advance(r, t, e);
    }

    private static void advance(Review r, Turn t, Event e) {
        if (!(t.origin() instanceof Turn.Origin.Unit)) throw new IllegalArgumentException("a " + EventCodec.toJson(e).get("ev") + " for a legacy turn");
        var next = t.progress().accept(e).orElseThrow(() -> new IllegalArgumentException(
                "a " + EventCodec.toJson(e).get("ev") + " for turn " + t.n() + " of " + r.id() + ", which is " + t.stateKey()));
        replace(r, t.with(next));
    }

    private static boolean answer(List<Event> kept, ReviewId id, TurnNo turn) {
        return kept.stream().anyMatch(e -> e instanceof Event.Answer a && a.id().equals(id) && a.turn().equals(turn));
    }
}
