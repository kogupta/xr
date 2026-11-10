package xr.plan;

import xr.cli.ExitCode;
import xr.json.Json;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/// The verdict a reviewer ends its answer with (nudge.md, nudge-plan.md, plan-verdict.schema.json). Text that does not parse into one of these is malformed and is never read as AGREE.
///
/// [#fromJson] is the one place a verdict object is checked: the properties the schema requires and no others, the enums, AGREE with no findings and REVISE or BLOCKED with at least one, and unique finding ids. The records repeat the last two rules, so a verdict built in code cannot break them either.
public sealed interface PlanVerdict {
    /// The top-level JSON property names of the schema.
    List<String> FIELDS = List.of("verdict", "summary", "findings");

    String summary();

    record Agree(String summary) implements PlanVerdict {
        public Agree {
            Objects.requireNonNull(summary, "summary");
        }
    }

    /// `findings` is never empty and its ids are unique.
    record Revise(String summary, List<Finding> findings) implements PlanVerdict {
        public Revise {
            Objects.requireNonNull(summary, "summary");
            findings = checked(Decision.REVISE, findings);
        }
    }

    /// `findings` is never empty and its ids are unique.
    record Blocked(String summary, List<Finding> findings) implements PlanVerdict {
        public Blocked {
            Objects.requireNonNull(summary, "summary");
            findings = checked(Decision.BLOCKED, findings);
        }
    }

    /// The `verdict` values of plan-verdict.schema.json.
    enum Decision {
        AGREE, REVISE, BLOCKED;

        public static Optional<Decision> of(String key) {
            return Arrays.stream(values()).filter(d -> d.name().equals(key)).findFirst();
        }
    }

    private static List<Finding> checked(Decision d, List<Finding> findings) {
        var copy = List.copyOf(findings);
        if (copy.isEmpty()) throw new MalformedVerdict(d + " with no findings");
        var ids = new HashSet<FindingId>();
        for (var f : copy) {
            if (!ids.add(f.id())) throw new MalformedVerdict("duplicate finding id " + f.id());
        }
        return copy;
    }

    static PlanVerdict of(Decision decision, String summary, List<Finding> findings) {
        return switch (decision) {
            case AGREE -> {
                if (!findings.isEmpty()) throw new MalformedVerdict("AGREE with " + findings.size() + " finding(s)");
                yield new Agree(summary);
            }
            case REVISE -> new Revise(summary, findings);
            case BLOCKED -> new Blocked(summary, findings);
        };
    }

    default Decision decision() {
        return switch (this) {
            case Agree a -> Decision.AGREE;
            case Revise r -> Decision.REVISE;
            case Blocked b -> Decision.BLOCKED;
        };
    }

    default List<Finding> findings() {
        return switch (this) {
            case Agree a -> List.of();
            case Revise r -> r.findings();
            case Blocked b -> b.findings();
        };
    }

    /// The whole text when it is one JSON object, else the last fenced json block of it.
    static PlanVerdict parse(String text) {
        return fromJson(answerObject(text));
    }

    /// A model's structured output: exactly the schema's properties.
    static PlanVerdict fromJson(Json.Obj obj) {
        return fromJson(obj, Set.of(), Set.of());
    }

    /// `extraTop` and `extraFinding` are the property names allowed besides the schema's: the event log stores a verdict next to `ev`, `id` and `turn`, and each finding with its `evidenceCheck`.
    static PlanVerdict fromJson(Json.Obj obj, Set<String> extraTop, Set<String> extraFinding) {
        var verdict = field(obj, "verdict");
        var summary = field(obj, "summary");
        var findings = findings(obj, extraFinding);
        noOtherFields(obj, FIELDS, extraTop, "the verdict");
        var decision = Decision.of(verdict).orElseThrow(() -> malformed("unknown verdict '" + verdict + "'"));
        return of(decision, summary, findings);
    }

    /// The schema's JSON for this verdict, the properties in schema order.
    static Map<String, Object> toJson(PlanVerdict v) {
        var m = new LinkedHashMap<String, Object>();
        m.put("verdict", v.decision().name());
        m.put("summary", v.summary());
        m.put("findings", v.findings().stream().map(PlanVerdict::toJson).toList());
        return m;
    }

    static LinkedHashMap<String, Object> toJson(Finding f) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", f.id().value());
        m.put("severity", f.severity().key());
        m.put("claim", f.claim());
        m.put("evidence", f.evidence());
        m.put("required_change", f.requiredChange());
        return m;
    }

    static String label(PlanVerdict v) {
        return v.decision().name();
    }

    /// The exit code of a valid verdict (malformed answers are handled by planRound).
    static ExitCode exitCode(PlanVerdict v) {
        return switch (v) {
            case Agree a -> ExitCode.OK;
            case Revise r -> ExitCode.REVISE;
            case Blocked b -> ExitCode.BLOCKED;
        };
    }

    static List<Finding> findingsOf(PlanVerdict v) {
        return v.findings();
    }

    private static MalformedVerdict malformed(String why) {
        return new MalformedVerdict(why);
    }

    /// The JSON object a final answer ends with: the whole text when it is one object, else its last fenced json block. [xr.envelope.Envelope] reads answers the same way.
    static Json.Obj answerObject(String text) {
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

    private static void noOtherFields(Json.Obj obj, List<String> fields, Set<String> extra, String what) {
        for (var key : obj.fields().keySet()) {
            if (!fields.contains(key) && !extra.contains(key)) throw malformed(what + " has a field the schema does not allow: '" + key + "'");
        }
    }

    private static List<Finding> findings(Json.Obj obj, Set<String> extra) {
        if (!(obj.get("findings") instanceof Json.Arr(List<Json> items))) throw malformed("field 'findings' is missing or not an array");
        var out = new ArrayList<Finding>();
        var ids = new HashSet<FindingId>();
        for (var item : items) {
            if (!(item instanceof Json.Obj f)) throw malformed("a finding is not an object");
            var raw = field(f, "id");
            FindingId id;
            try {
                id = new FindingId(raw);
            } catch (IllegalArgumentException e) {
                throw malformed(raw.isBlank() ? "a finding has an empty id" : e.getMessage());
            }
            var severity = field(f, "severity");
            var finding = new Finding(id, Finding.Severity.of(severity)
                    .orElseThrow(() -> malformed("finding " + id + " has unknown severity '" + severity + "'")),
                    field(f, "claim"), field(f, "evidence"), field(f, "required_change"));
            noOtherFields(f, Finding.FIELDS, extra, "finding " + id);
            if (!ids.add(id)) throw malformed("duplicate finding id " + id);
            out.add(finding);
        }
        return List.copyOf(out);
    }
}
