package xr.plan;

import xr.chore.Chore;
import xr.cli.UserError;
import xr.envelope.Envelope;
import xr.markdown.Markdown;
import xr.session.Review;
import xr.session.TurnResult;
import xr.state.Event;
import xr.state.History;
import xr.state.TurnNo;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

/// The plan review loop between turns: dispositions for the open findings, and the verdict of each round.
public final class PlanRounds {
    private PlanRounds() {}

    /// The disposition line shape: id, resolution, and an optional " - reason" tail (checked by [#dispositions]).
    static final java.util.regex.Pattern DISPOSITION = java.util.regex.Pattern.compile("([^:\\s]+):\\s*(\\S+)(?:\\s+-\\s*(.*))?");
    private static final java.util.regex.Pattern FIX_REFERENCE = java.util.regex.Pattern.compile("\\b(?:C[0-9]+|Goal)\\b");

    /// The `## Dispositions` lines of an `ask` message, checked against the open finding ids before any turn starts.
    static List<Disposition> dispositions(String message, List<FindingId> open) {
        var openKeys = open.stream().map(FindingId::value).toList();
        var section = Markdown.section(message, "dispositions");
        if (section.isEmpty()) {
            if (open.isEmpty()) return List.of();
            throw new UserError("the message needs a \"## Dispositions\" section with one line per open finding: " + String.join(", ", openKeys));
        }
        var out = new ArrayList<Disposition>();
        var seen = new java.util.HashSet<String>();
        for (var line : section.get().lines().stream().filter(l -> !l.isBlank()).map(String::strip).toList()) {
            var m = DISPOSITION.matcher(line.startsWith("- ") ? line.substring(2).strip() : line);
            if (!m.matches()) {
                throw new UserError("a disposition line reads `<id>: accepted|rejected|superseded - <reason>`; got: " + line);
            }
            var id = m.group(1);
            var key = m.group(2);
            var reason = m.group(3) == null ? "" : m.group(3).strip();
            var resolution = Disposition.Resolution.of(key)
                    .orElseThrow(() -> new UserError("unknown resolution '" + key + "' for " + id + "; valid: accepted, rejected, superseded, fix, defer, reject"));
            if (reason.isEmpty()) throw new UserError(id + " has no reason after '" + key + " -'");
            if (resolution == Disposition.Resolution.FIX && !FIX_REFERENCE.matcher(reason).find()) {
                throw new UserError("a fix disposition names the check (C<n>) or the Goal it protects; got: " + line);
            }
            if (!openKeys.contains(id)) {
                throw new UserError(id + " is not an open finding (open: " + (open.isEmpty() ? "none" : String.join(", ", openKeys)) + ")");
            }
            if (!seen.add(id)) throw new UserError(id + " has more than one disposition line");
            out.add(new Disposition(new FindingId(id), resolution, reason));
        }
        for (var id : openKeys) {
            if (!seen.contains(id)) throw new UserError("no disposition for open finding " + id);
        }
        return List.copyOf(out);
    }

    /// The dispositions of an `ask` on a plan review, checked against the open findings ([History#openFindings]). An accepted finding with an unchanged plan only warns.
    public static List<Disposition> planDispositions(History history, Review review, PlanSpec plan, String message) throws IOException {
        var last = history.lastValidVerdict(review.id());
        var found = dispositions(message, history.openFindings(review.id()));
        var sha = Chore.sha256(Files.readAllBytes(plan.path()));
        if (last.isPresent() && last.get().planSha256().equals(Optional.of(sha))
                && found.stream().anyMatch(d -> d.resolution() == Disposition.Resolution.ACCEPTED || d.resolution() == Disposition.Resolution.FIX)) {
            System.err.println("xr: warning: a finding is accepted but " + plan.path() + " is unchanged since round "
                    + last.get().turn() + "; check that the plan was revised");
        }
        return found;
    }

    /// The ids of the findings of a verdict; none when there is no valid verdict yet.
    public static List<FindingId> openIds(Optional<Event.Verdict> verdict) {
        return verdict.map(v -> v.findings().stream().map(Finding::id).toList()).orElse(List.of());
    }

    /// The verdict event of a plan or review turn's answer (see [Envelope#read]): valid for a done envelope, with each finding's evidence checked; malformed for an answer that is not an envelope; none for status question, blocked or failed, which carry no verdict.
    public static Optional<Event.Verdict> verdictEvent(Review review, TurnNo n, Envelope.Reading reading, Optional<String> planSha, Instant now) {
        Event.Outcome outcome = switch (reading) {
            case Envelope.Reading.Malformed(var error) -> new Event.Outcome.Malformed(error);
            case Envelope.Reading.Valid(var envelope) -> {
                if (envelope.verdict().isEmpty()) yield null;
                var verdict = envelope.verdict().get();
                var checks = new LinkedHashMap<FindingId, EvidenceCheck.Result>();
                for (var f : verdict.findings()) checks.put(f.id(), EvidenceCheck.check(f.evidence(), review.project()));
                yield new Event.Outcome.Valid(verdict, checks);
            }
        };
        return Optional.ofNullable(outcome).map(o -> new Event.Verdict(review.id(), n, Optional.of(now), o, planSha));
    }

    /// The verdict event of a turn's log: the structured output when the harness returned one, else the final text.
    static Optional<Event.Verdict> verdictEvent(Review review, TurnNo n, TurnResult events, Optional<String> planSha, Instant now) {
        return verdictEvent(review, n, Envelope.read(events, Envelope.Expect.VERDICT), planSha, now);
    }

    /// The dispositions of an `ask` on a code review: like a plan round, every open finding of the last valid verdict needs one line.
    public static List<Disposition> reviewDispositions(History history, Review review, String message) {
        return dispositions(message, history.openFindings(review.id()));
    }
}
