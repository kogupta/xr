package xr.plan;

import xr.chore.Chore;
import xr.cli.ExitCode;
import xr.cli.UserError;
import xr.json.Json;
import xr.markdown.Markdown;
import xr.session.Review;
import xr.session.Reviews;
import xr.session.TurnResult;

import java.io.IOException;
import java.nio.file.Files;
import java.util.*;

/// The plan review loop between turns: dispositions for the open findings, and the verdict of each round.
public final class PlanRounds {
    private PlanRounds() {}

    /// The disposition line shape: id, resolution, and an optional " - reason" tail (checked by [#dispositions]).
    static final java.util.regex.Pattern DISPOSITION = java.util.regex.Pattern.compile("([^:\\s]+):\\s*(\\S+)(?:\\s+-\\s*(.*))?");

    /// The `## Dispositions` lines of an `ask` message, checked against the open finding ids before any turn starts.
    static List<Disposition> dispositions(String message, List<String> open) {
        var section = Markdown.section(message, "dispositions");
        if (section.isEmpty()) {
            if (open.isEmpty()) return List.of();
            throw new UserError("the message needs a \"## Dispositions\" section with one line per open finding: " + String.join(", ", open));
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
            if (!open.contains(id)) {
                throw new UserError(id + " is not an open finding (open: " + (open.isEmpty() ? "none" : String.join(", ", open)) + ")");
            }
            if (!seen.add(id)) throw new UserError(id + " has more than one disposition line");
            out.add(new Disposition(id, resolution, reason));
        }
        for (var id : open) {
            if (!seen.contains(id)) throw new UserError("no disposition for open finding " + id);
        }
        return List.copyOf(out);
    }

    /// The dispositions of an `ask` on a plan review, checked against the last valid verdict's findings. An accepted finding with an unchanged plan only warns.
    public static List<Disposition> planDispositions(Review review, PlanSpec plan, String message) throws IOException {
        var last = lastValidVerdict(review.id());
        var found = dispositions(message, openIds(last));
        var sha = Chore.sha256(Files.readAllBytes(plan.path()));
        if (last.isPresent() && sha.equals(last.get().str("planSha256"))
                && found.stream().anyMatch(d -> d.resolution() == Disposition.Resolution.ACCEPTED)) {
            System.err.println("xr: warning: a finding is accepted but " + plan.path() + " is unchanged since round "
                    + (int) last.get().num("turn") + "; check that the plan was revised");
        }
        return found;
    }

    /// The verdict events of one review, in order.
    public static List<Json.Obj> verdicts(String id) throws IOException {
        return Reviews.events().stream().filter(ev -> "verdict".equals(ev.str("ev")) && id.equals(ev.str("id"))).toList();
    }

    /// The last verdict event that is not malformed: the round whose findings are open.
    public static Optional<Json.Obj> lastValidVerdict(String id) throws IOException {
        return verdicts(id).stream().filter(ev -> !"MALFORMED".equals(ev.str("verdict"))).reduce((a, b) -> b);
    }

    /// The ids of the findings in a verdict event; none when there is no valid verdict yet.
    public static List<String> openIds(Optional<Json.Obj> verdict) {
        if (verdict.isEmpty() || !(verdict.get().get("findings") instanceof Json.Arr(List<Json> items))) return List.of();
        return items.stream().map(i -> ((Json.Obj) i).str("id")).toList();
    }

    static LinkedHashMap<String, Object> findingJson(Finding f) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", f.id());
        m.put("severity", f.severity().key());
        m.put("claim", f.claim());
        m.put("evidence", f.evidence());
        m.put("required_change", f.requiredChange());
        return m;
    }

    public static Map<String, Object> dispositionsEvent(String id, int turn, List<Disposition> items) {
        var ev = new LinkedHashMap<String, Object>();
        ev.put("ev", "dispositions");
        ev.put("id", id);
        ev.put("turn", turn);
        ev.put("items", items.stream().map(d -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", d.id());
            m.put("resolution", d.resolution().key());
            m.put("reason", d.reason());
            return m;
        }).toList());
        return ev;
    }

    /// After a plan turn: the verdict event (malformed ones included), the loop lines, and the exit code. 1 when the harness failed, 5 malformed, 6 a REVISE at the round limit.
    public static int planRound(Review review, PlanSpec plan, int n, int exit, TurnResult events, String planSha) throws IOException {
        if (exit != 0) return ExitCode.FAILED.code;
        var ev = new LinkedHashMap<String, Object>();
        ev.put("ev", "verdict");
        ev.put("id", review.id());
        ev.put("turn", n);
        PlanVerdict verdict;
        try {
            verdict = PlanVerdict.parse(events.structured().map(Json::render).orElse(events.finalText()));
        } catch (MalformedVerdict e) {
            ev.put("verdict", "MALFORMED");
            ev.put("error", e.getMessage());
            ev.put("planSha256", planSha);
            Reviews.append(ev);
            IO.println("verdict: MALFORMED (" + e.getMessage() + ")");
            return ExitCode.MALFORMED.code;
        }
        ev.put("verdict", PlanVerdict.label(verdict));
        ev.put("summary", verdict.summary());
        ev.put("findings", PlanVerdict.findingsOf(verdict).stream().map(PlanRounds::findingJson).toList());
        ev.put("planSha256", planSha);
        Reviews.append(ev);
        IO.println("verdict: " + PlanVerdict.label(verdict));
        if (!(verdict instanceof PlanVerdict.Revise) || !plan.loop()) return PlanVerdict.exitCode(verdict).code;
        var open = PlanVerdict.findingsOf(verdict).stream().map(Finding::id).toList();
        IO.println("round " + n + "/" + plan.maxRounds() + "  open: " + String.join(",", open));
        if (n >= plan.maxRounds()) {
            IO.println("round limit reached; the open findings go to the user");
            return ExitCode.ROUND_LIMIT.code;
        }
        IO.println("next: xr ask " + review.id() + " @<dispositions file>");
        return ExitCode.REVISE.code;
    }
}
