package xr.state;

import xr.cli.UserError;
import xr.session.Kind;
import xr.session.Review;
import xr.session.Turn;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/// The event log as read: its events in order, the lines that were skipped and why, and the sessions folded from the events.
///
/// A line is skipped, never fatal, when it does not parse into an [Event] (see [EventCodec]) or does not fit the session it names: a later start for a session with no turn-1 start, or a start whose settings do not match the session kind. Skipped lines are counted and named in one warning (see [StateLog#read]), so a truncated last line or a hand edit does not stop every command.
public final class History {
    /// A line of the log that is not part of the history. `line` is 1-based.
    public record Skipped(int line, String reason) {}

    record Numbered(int line, Event event) {}

    private final List<Event> events;
    private final List<Skipped> skipped;
    private final Map<ReviewId, Review> reviews;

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

    /// Every session, in the order of its first start.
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

    /// The verdict events of one session, in order.
    public List<Event.Verdict> verdicts(ReviewId id) {
        return events.stream().filter(e -> e instanceof Event.Verdict v && v.id().equals(id)).map(Event.Verdict.class::cast).toList();
    }

    /// The last verdict that is not malformed: the round whose findings are open.
    public Optional<Event.Verdict> lastValidVerdict(ReviewId id) {
        return verdicts(id).stream().filter(v -> v.valid().isPresent()).reduce((a, b) -> b);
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

    private final Map<ReviewId, Event.Opening> openings = new LinkedHashMap<>();

    private Map<ReviewId, Review> fold(List<Numbered> numbered, List<Skipped> skips, List<Event> kept) {
        var out = new LinkedHashMap<ReviewId, Review>();
        for (var n : numbered) {
            var ev = n.event();
            switch (ev) {
                case Event.Start s -> {
                    var r = out.get(s.id());
                    if (r == null && s.opening().isEmpty()) {
                        skips.add(new Skipped(n.line(), "start of turn " + s.turn() + " for " + s.id() + ", which has no turn-1 start"));
                        continue;
                    }
                    if (r == null) {
                        var o = s.opening().get();
                        openings.put(s.id(), o);
                        r = new Review(s.id(), o.kind(), o.model(), o.project(), List.of(), o.title(), o.runDir(), Optional.empty(), new ArrayList<>());
                    }
                    try {
                        r = r.withKind(switch (r.kind()) {
                            case Kind.Chore c when s.settings() instanceof Event.TurnSettings.Chore -> c;
                            case Kind.Agent a when s.settings() instanceof Event.TurnSettings.Agent(var thinking, var ide) -> a.withIde(ide);
                            default -> throw new IllegalArgumentException("turn " + s.turn() + " settings do not fit a " + r.kind().key() + " session");
                        });
                    } catch (RuntimeException e) {
                        skips.add(new Skipped(n.line(), e.getMessage()));
                        continue;
                    }
                    if (s.addDirs().isPresent()) r = r.withAddDirs(s.addDirs().get());
                    r.turns().add(new Turn(s.turn(), s.ts(), new Turn.State.Running(), s.pid(), s.pidStart(), s.log(), s.settings().effort()));
                    out.put(s.id(), r);
                }
                case Event.End e -> {
                    var r = out.get(e.id());
                    if (r != null) {
                        r.turns().replaceAll(t -> t.n().equals(e.turn()) ? t.ended(e.ts(), e.exit()) : t);
                        if (e.session().isPresent() && r.session().isEmpty()) out.put(e.id(), r.withSession(e.session().get()));
                    }
                }
                default -> { }
            }
            kept.add(ev);
        }
        return out;
    }
}
