package xr.plan;

import xr.chore.Chore;
import xr.cli.ExitCode;
import xr.cli.UserError;
import xr.envelope.Envelope;
import xr.json.Json;
import xr.markdown.Markdown;
import xr.session.Review;
import xr.session.Reviews;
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
                    .orElseThrow(() -> new UserError("unknown resolution '" + key + "' for " + id + "; valid: accepted, rejected, superseded"));
            if (reason.isEmpty()) throw new UserError(id + " has no reason after '" + key + " -'");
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

    /// The dispositions of an `ask` on a plan review, checked against the last valid verdict's findings. An accepted finding with an unchanged plan only warns.
    public static List<Disposition> planDispositions(History history, Review review, PlanSpec plan, String message) throws IOException {
        var last = history.lastValidVerdict(review.id());
        var found = dispositions(message, openIds(last));
        var sha = Chore.sha256(Files.readAllBytes(plan.path()));
        if (last.isPresent() && last.get().planSha256().equals(Optional.of(sha))
                && found.stream().anyMatch(d -> d.resolution() == Disposition.Resolution.ACCEPTED)) {
            System.err.println("xr: warning: a finding is accepted but " + plan.path() + " is unchanged since round "
                    + last.get().turn() + "; check that the plan was revised");
        }
        return found;
    }

    /// The ids of the findings of a verdict; none when there is no valid verdict yet.
    public static List<FindingId> openIds(Optional<Event.Verdict> verdict) {
        return verdict.map(v -> v.findings().stream().map(Finding::id).toList()).orElse(List.of());
    }

    /// After a code review turn: the findings as a verdict event, like a plan round's. A review keeps its harness exit code: a malformed or missing findings block only warns, since the review's text is still the answer.
    public static int reviewRound(Review review, TurnNo n, int exit, TurnResult events) throws IOException {
        if (exit != 0) return exit;
        var recorded = recordVerdict(review, n, Envelope.read(events, Envelope.Expect.VERDICT), Optional.empty());
        recorded.filter(v -> !v.findings().isEmpty()).ifPresent(v -> {
            IO.println("findings: " + v.findings().stream().map(f -> f.id().value()).collect(java.util.stream.Collectors.joining(",")));
            IO.println("label them: xr label " + review.id() + " --source <harness:model> F1=accept:verified F2=reject:verified ...");
        });
        return exit;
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

    /// Appends the verdict event of a turn, a malformed one included, and prints it. Empty when malformed or when the turn ended without a verdict (a question, blocked or failed envelope).
    static Optional<PlanVerdict> recordVerdict(Review review, TurnNo n, Envelope.Reading reading, Optional<String> planSha) throws IOException {
        var found = verdictEvent(review, n, reading, planSha, Instant.now());
        if (found.isEmpty()) {
            if (reading instanceof Envelope.Reading.Valid(var e)) IO.println("status: " + e.status().key() + "  " + e.summary());
            return Optional.empty();
        }
        var ev = found.get();
        Reviews.append(ev);
        switch (ev.outcome()) {
            case Event.Outcome.Malformed(var error) -> IO.println("verdict: MALFORMED (" + error + ")");
            case Event.Outcome.Valid(var v, var checks) -> IO.println("verdict: " + v.decision());
        }
        return ev.valid();
    }

    /// The dispositions of an `ask` on a code review: optional, but when the message has a `## Dispositions` section it covers every open finding.
    public static List<Disposition> reviewDispositions(History history, Review review, String message) {
        if (Markdown.section(message, "dispositions").isEmpty()) return List.of();
        return dispositions(message, openIds(history.lastValidVerdict(review.id())));
    }

    /// After a plan turn: the verdict event (malformed ones included), the next step after a REVISE, and the exit code. 1 when the harness failed, 5 malformed.
    public static int planRound(Review review, PlanSpec plan, TurnNo n, int exit, TurnResult events, String planSha) throws IOException {
        if (exit != 0) return ExitCode.FAILED.code;
        var reading = Envelope.read(events, Envelope.Expect.VERDICT);
        var recorded = recordVerdict(review, n, reading, Optional.ofNullable(planSha));
        if (recorded.isEmpty()) {
            return switch (reading) {
                case Envelope.Reading.Malformed m -> ExitCode.MALFORMED.code;
                case Envelope.Reading.Valid(Envelope.Question q) -> ExitCode.QUESTION.code;
                case Envelope.Reading.Valid(Envelope.Blocked b) -> ExitCode.WORKER_BLOCKED.code;
                case Envelope.Reading.Valid v -> ExitCode.FAILED.code;
            };
        }
        var verdict = recorded.get();
        if (!(verdict instanceof PlanVerdict.Revise)) return PlanVerdict.exitCode(verdict).code;
        var open = verdict.findings().stream().map(f -> f.id().value()).toList();
        IO.println("round " + n + "  open: " + String.join(",", open));
        IO.println("next: xr ask " + review.id() + " @<dispositions file>");
        return ExitCode.REVISE.code;
    }
}
