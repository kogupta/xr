package xr.plan;

import xr.cli.UserError;
import xr.state.AgentRef;
import xr.state.Event;
import xr.state.History;
import xr.state.ReviewId;

import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

/// How well each reviewer (kind, harness, model, effort) does, from the event log: its findings, their mechanical evidence check, the orchestrator's dispositions and the labels agents gave its findings (`xr label`).
///
/// Precision counts only independent labels: a label whose basis is `verified` or `outcome` from an agent that is not the reviewer's own model, or the outcome check (a later commit changed the cited lines of an accepted finding, see [Outcome]). The orchestrator accepted 314 of 326 plan findings in its first month, so its dispositions are shown and never used as precision, and an `unverified` or self-graded label is shown per source and never counted.
public final class Calibration {
    private Calibration() {}

    /// Fewer independent labels than this and a precision figure is noise.
    public static final int MIN_LABELS = 30;

    /// The source name the outcome check's derived labels go under.
    public static final String OUTCOME_SOURCE = "outcome";

    public record Reviewer(String kind, String harness, String model, String effort) {}

    public record FindingKey(ReviewId review, FindingId finding) {}

    /// The latest labels of one source on one reviewer's findings. `self` when the source is the reviewer's own model: none of them count.
    public static final class SourceTally {
        public int accepted, rejected, unverified;
        public boolean self;
    }

    public static final class Row {
        public int findings, checked, verified, accepted, rejected, superseded, independentAccepted, independentRejected;
        public final SortedMap<String, SourceTally> sources = new TreeMap<>();

        public OptionalDouble verifiedShare() {
            return checked == 0 ? OptionalDouble.empty() : OptionalDouble.of((double) verified / checked);
        }

        /// The share of independently labelled findings that were accepted; empty below MIN_LABELS.
        public OptionalDouble precision() {
            var n = independentAccepted + independentRejected;
            return n < MIN_LABELS ? OptionalDouble.empty() : OptionalDouble.of((double) independentAccepted / n);
        }
    }

    /// A finding as first reported: by whom, when, with which evidence and evidence check.
    record Reported(Reviewer reviewer, AgentRef agent, Path project, Optional<Instant> at, Finding finding, Optional<EvidenceCheck.Result> check) {}

    /// Every finding of the log, once per review (its id stays the same across rounds): the first verdict that reports it.
    static LinkedHashMap<FindingKey, Reported> reported(History history) {
        var effortAt = new HashMap<String, String>();
        var out = new LinkedHashMap<FindingKey, Reported>();
        for (var ev : history.events()) {
            switch (ev) {
                case Event.Start s -> s.settings().effort().ifPresent(t -> effortAt.put(s.id() + "#" + s.turn(), t.key()));
                case Event.Launch l -> l.settings().effort().ifPresent(t -> effortAt.put(l.id() + "#" + l.turn(), t.key()));
                case Event.Verdict v -> {
                    var opening = history.opening(v.id());
                    if (opening.isEmpty()) continue;
                    var o = opening.get();
                    var reviewer = new Reviewer(o.kind().key(), o.kind().harness().name(), o.model(), effortAt.getOrDefault(v.id() + "#" + v.turn(), "-"));
                    for (var f : v.findings()) {
                        out.putIfAbsent(new FindingKey(v.id(), f.id()),
                                new Reported(reviewer, o.reviewer(), o.project(), history.verdictTime(v), f, v.evidenceCheck(f.id())));
                    }
                }
                default -> { }
            }
        }
        return out;
    }

    /// The findings the orchestrator accepted last, with a `path:line` citation: what the outcome check looks at.
    public static List<Outcome.Candidate> outcomeCandidates(History history) {
        var latest = latestDispositions(history);
        var out = new ArrayList<Outcome.Candidate>();
        reported(history).forEach((key, r) -> {
            if ((latest.get(key) == Disposition.Resolution.ACCEPTED || latest.get(key) == Disposition.Resolution.FIX) && r.at().isPresent()) {
                out.add(new Outcome.Candidate(key, r.project(), r.at().get(), r.finding().evidence()));
            }
        });
        return out;
    }

    private static Map<FindingKey, Disposition.Resolution> latestDispositions(History history) {
        var out = new HashMap<FindingKey, Disposition.Resolution>();
        for (var ev : history.events()) {
            if (ev instanceof Event.Dispositions d) d.items().forEach(i -> out.put(new FindingKey(d.id(), i.id()), i.resolution()));
        }
        return out;
    }

    /// One row per reviewer. `outcomeChanged` are the accepted findings whose cited lines a later commit changed ([Outcome#changed]); each counts as an independent accept unless an independent agent label says otherwise.
    public static Map<Reviewer, Row> rows(History history, Set<FindingKey> outcomeChanged) {
        var reported = reported(history);
        var disposition = latestDispositions(history);
        // per finding, per source: the latest label of that source
        var bySource = new HashMap<FindingKey, LinkedHashMap<AgentRef, Event.LabelItem>>();
        for (var ev : history.events()) {
            if (!(ev instanceof Event.Label l)) continue;
            for (var item : l.items()) {
                var labels = bySource.computeIfAbsent(new FindingKey(l.id(), item.id()), k -> new LinkedHashMap<>());
                labels.remove(l.source()); // re-insert, so iteration order is the order of each source's latest label
                labels.put(l.source(), item);
            }
        }
        var out = new TreeMap<Reviewer, Row>(Comparator.comparing(Reviewer::kind).thenComparing(Reviewer::harness).thenComparing(Reviewer::model)
                .thenComparing(Reviewer::effort));
        reported.forEach((key, r) -> {
            var row = out.computeIfAbsent(r.reviewer(), x -> new Row());
            row.findings++;
            r.check().filter(c -> c != EvidenceCheck.Result.NO_REF).ifPresent(c -> {
                row.checked++;
                if (c == EvidenceCheck.Result.VERIFIED) row.verified++;
            });
            switch (disposition.get(key)) {
                case ACCEPTED, FIX -> row.accepted++;
                case REJECTED, REJECT -> row.rejected++;
                case SUPERSEDED -> row.superseded++;
                case DEFER -> { }
                case null -> { }
            }
            Optional<Event.Judgement> counted = Optional.empty();
            for (var e : bySource.getOrDefault(key, new LinkedHashMap<>()).entrySet()) {
                var self = e.getKey().sameModel(r.agent());
                var tally = row.sources.computeIfAbsent(e.getKey().key(), s -> new SourceTally());
                tally.self |= self;
                var item = e.getValue();
                if (!item.basis().independent()) {
                    tally.unverified++;
                    continue;
                }
                if (item.label() == Event.Judgement.ACCEPT) tally.accepted++;
                else tally.rejected++;
                if (!self) counted = Optional.of(item.label());
            }
            if (outcomeChanged.contains(key)) {
                row.sources.computeIfAbsent(OUTCOME_SOURCE, s -> new SourceTally()).accepted++;
                if (counted.isEmpty()) counted = Optional.of(Event.Judgement.ACCEPT);
            }
            counted.ifPresent(j -> {
                if (j == Event.Judgement.ACCEPT) row.independentAccepted++;
                else row.independentRejected++;
            });
        });
        return out;
    }

    /// The `F1=accept:verified F2=reject:unverified` arguments of `xr label`, checked against the review's finding ids.
    public static List<Event.LabelItem> parseLabels(List<String> args, Set<FindingId> known) {
        var out = new LinkedHashMap<FindingId, Event.LabelItem>();
        var shape = java.util.regex.Pattern.compile("([^=\\s:]+)=(accept|reject):(verified|outcome|unverified)");
        var knownKeys = known.stream().map(FindingId::value).toList();
        for (var a : args) {
            var m = shape.matcher(a);
            if (!m.matches()) throw new UserError("a label reads <finding id>=accept|reject:verified|outcome|unverified; got: " + a);
            var id = new FindingId(m.group(1));
            if (!known.contains(id)) {
                throw new UserError(id + " is not a finding of this review (findings: " + (known.isEmpty() ? "none" : String.join(", ", knownKeys)) + ")");
            }
            if (out.containsKey(id)) throw new UserError(id + " is labelled twice");
            out.put(id, new Event.LabelItem(id, Event.Judgement.of(m.group(2)).orElseThrow(), Event.Basis.of(m.group(3)).orElseThrow()));
        }
        if (out.isEmpty()) throw new UserError("label needs at least one <finding id>=accept|reject:<basis>");
        return List.copyOf(out.values());
    }

    /// Refuses a label from the reviewer's own model: an agent does not grade its own findings.
    public static void checkNotSelf(AgentRef source, AgentRef reviewer, ReviewId id) {
        if (source.sameModel(reviewer)) {
            throw new UserError("--source " + source + " is the reviewer of " + id + " (" + reviewer + "); a model does not label its own findings");
        }
    }
}
