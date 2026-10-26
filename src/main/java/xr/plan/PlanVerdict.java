package xr.plan;

import xr.cli.ExitCode;
import xr.json.Json;

import java.util.ArrayList;
import java.util.List;

/// The verdict a plan reviewer ends its answer with (nudge-plan.md, plan-verdict.schema.json). Text that does not parse into one of these is malformed and is never read as AGREE.
public sealed interface PlanVerdict {
    String summary();

    record Agree(String summary) implements PlanVerdict {}

    /// `findings` is never empty.
    record Revise(String summary, List<Finding> findings) implements PlanVerdict {}

    /// `findings` is never empty.
    record Blocked(String summary, List<Finding> findings) implements PlanVerdict {}

    /// The whole text when it is one JSON object, else the last fenced json block of it.
    static PlanVerdict parse(String text) {
        var obj = object(text);
        var verdict = field(obj, "verdict");
        var summary = field(obj, "summary");
        var findings = findings(obj);
        return switch (verdict) {
            case "AGREE" -> {
                if (!findings.isEmpty()) throw malformed("AGREE with " + findings.size() + " finding(s)");
                yield new Agree(summary);
            }
            case "REVISE" -> {
                if (findings.isEmpty()) throw malformed("REVISE with no findings");
                yield new Revise(summary, findings);
            }
            case "BLOCKED" -> {
                if (findings.isEmpty()) throw malformed("BLOCKED with no findings");
                yield new Blocked(summary, findings);
            }
            default -> throw malformed("unknown verdict '" + verdict + "'");
        };
    }

    static String label(PlanVerdict v) {
        return switch (v) {
            case Agree a -> "AGREE";
            case Revise r -> "REVISE";
            case Blocked b -> "BLOCKED";
        };
    }

    /// The exit code of a verdict (malformed and the round limit have their own, see planRound).
    static ExitCode exitCode(PlanVerdict v) {
        return switch (v) {
            case Agree a -> ExitCode.OK;
            case Revise r -> ExitCode.REVISE;
            case Blocked b -> ExitCode.BLOCKED;
        };
    }

    static List<Finding> findingsOf(PlanVerdict v) {
        return switch (v) {
            case Agree a -> List.of();
            case Revise r -> r.findings();
            case Blocked b -> b.findings();
        };
    }

    private static MalformedVerdict malformed(String why) {
        return new MalformedVerdict(why);
    }

    private static Json.Obj object(String text) {
        try {
            if (Json.parse(text.strip()) instanceof Json.Obj whole) return whole;
        } catch (RuntimeException notOneValue) {
            // not a single JSON value: the fenced block below is the answer
        }
        var block = lastJsonFence(text);
        if (block == null) throw malformed("no JSON object in the answer, whole or in a fenced json block");
        Json parsed;
        try {
            parsed = Json.parse(block);
        } catch (RuntimeException e) {
            throw malformed("the fenced json does not parse: " + e.getMessage());
        }
        if (parsed instanceof Json.Obj o) return o;
        throw malformed("the fenced json is not an object");
    }

    private static String lastJsonFence(String text) {
        String last = null;
        StringBuilder open = null;
        for (var line : text.lines().toList()) {
            var t = line.strip();
            if (open == null) {
                if (t.equals("```json")) open = new StringBuilder();
            } else if (t.equals("```")) {
                last = open.toString();
                open = null;
            } else {
                open.append(line).append('\n');
            }
        }
        return last;
    }

    private static String field(Json.Obj obj, String key) {
        if (obj.str(key) == null) throw malformed("missing or non-string field '" + key + "'");
        return obj.str(key);
    }

    private static List<Finding> findings(Json.Obj obj) {
        if (!(obj.get("findings") instanceof Json.Arr(List<Json> items))) throw malformed("field 'findings' is missing or not an array");
        var out = new ArrayList<Finding>();
        var ids = new java.util.HashSet<String>();
        for (var item : items) {
            if (!(item instanceof Json.Obj f)) throw malformed("a finding is not an object");
            var id = field(f, "id");
            if (id.isBlank()) throw malformed("a finding has an empty id");
            var severity = field(f, "severity");
            var finding = new Finding(id, Finding.Severity.of(severity)
                    .orElseThrow(() -> malformed("finding " + id + " has unknown severity '" + severity + "'")),
                    field(f, "claim"), field(f, "evidence"), field(f, "required_change"));
            if (!ids.add(finding.id())) throw malformed("duplicate finding id " + finding.id());
            out.add(finding);
        }
        return List.copyOf(out);
    }
}
