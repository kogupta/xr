package xr.envelope;

import xr.json.Json;
import xr.plan.MalformedVerdict;
import xr.plan.PlanVerdict;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/// The JSON object every turn ends with: a status, a summary, and the one payload that status allows (docs/plans/orchestration.md, "The envelope"). [#parse] is the one place an answer is checked against the matrix; the records hold what each status carries, so an envelope that breaks the matrix cannot be built.
///
/// Every top-level key may be absent or null; both mean the same. A plan or review turn carries a [Verdict] when done, an impl or chore turn a [Report]. A bare plan-verdict object with no `status` key on a plan or review turn is the legacy shape and reads as done with that verdict.
public sealed interface Envelope {
    /// The top-level property names, in the order the schema lists them.
    List<String> FIELDS = List.of("status", "summary", "verdict", "questions", "blocked", "report");

    String summary();

    /// The work is finished; `payload` is the verdict of a plan or review turn, or the report of an impl or chore turn.
    record Done(String summary, Payload payload) implements Envelope {
        public Done {
            Objects.requireNonNull(summary, "summary");
            Objects.requireNonNull(payload, "payload");
        }
    }

    /// The worker needs answers before it can go on; ids are unique.
    record Question(String summary, List<Ask> questions) implements Envelope {
        public Question {
            Objects.requireNonNull(summary, "summary");
            questions = List.copyOf(questions);
            if (questions.isEmpty()) throw new MalformedEnvelope("status question with no questions");
            var ids = new HashSet<QuestionId>();
            for (var q : questions) {
                if (!ids.add(q.id())) throw new MalformedEnvelope("question id " + q.id() + " appears twice");
            }
        }
    }

    /// The worker cannot proceed for a reason outside the task (auth, approval, environment).
    record Blocked(String summary, Blocker blocker) implements Envelope {
        public Blocked {
            Objects.requireNonNull(summary, "summary");
            Objects.requireNonNull(blocker, "blocker");
        }
    }

    /// The worker gave up; an impl or chore turn may list the files it touched so far.
    record Failed(String summary, Optional<Report> report) implements Envelope {
        public Failed {
            Objects.requireNonNull(summary, "summary");
            Objects.requireNonNull(report, "report");
        }
    }

    /// What a done turn delivers.
    sealed interface Payload {}

    record Verdict(PlanVerdict verdict) implements Payload {
        public Verdict {
            Objects.requireNonNull(verdict, "verdict");
        }
    }

    /// `report` of an impl or chore turn. There is no outcome field: the envelope's status says whether the work succeeded.
    record Report(List<String> filesModified, Optional<String> reportPath) implements Payload {
        public Report {
            filesModified = List.copyOf(filesModified);
            Objects.requireNonNull(reportPath, "reportPath");
        }
    }

    record Ask(QuestionId id, String question, List<String> options, Optional<String> blocks) {
        public Ask {
            Objects.requireNonNull(id, "id");
            if (question == null || question.isBlank()) throw new MalformedEnvelope("question " + id + " is empty");
            options = List.copyOf(options);
            Objects.requireNonNull(blocks, "blocks");
        }
    }

    /// A question's id (`Q1`): it must fit a `Q1=<answer>` argument of `xr reply` and an XML attribute, so letters, digits, `.`, `_` and `-` only, starting with a letter or digit (`xr reply` reads an argument starting with `-` as a flag).
    record QuestionId(String value) {
        static final Pattern SHAPE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

        public QuestionId {
            if (value == null || !SHAPE.matcher(value).matches()) {
                throw new MalformedEnvelope("a question id is letters, digits, '.', '_' or '-', starting with a letter or digit: '" + value + "'");
            }
        }

        @Override
        public String toString() {
            return value;
        }
    }

    record Blocker(Reason reason, String detail) {
        public Blocker {
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(detail, "detail");
        }
    }

    enum Reason {
        AUTH, APPROVAL, MISSING_INPUT, ENVIRONMENT, OTHER;

        public String key() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }

        public static Optional<Reason> of(String key) {
            return Arrays.stream(values()).filter(r -> r.key().equals(key)).findFirst();
        }
    }

    enum Status {
        DONE, QUESTION, BLOCKED, FAILED;

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Optional<Status> of(String key) {
            return Arrays.stream(values()).filter(s -> s.key().equals(key)).findFirst();
        }
    }

    /// Which payload a turn delivers when done: plan and review turns a verdict, impl and chore turns a report.
    enum Expect {
        VERDICT, REPORT;

        public String schema() {
            return this == VERDICT ? "envelope-verdict.schema.json" : "envelope-report.schema.json";
        }
    }

    default Status status() {
        return switch (this) {
            case Done d -> Status.DONE;
            case Question q -> Status.QUESTION;
            case Blocked b -> Status.BLOCKED;
            case Failed f -> Status.FAILED;
        };
    }

    /// The verdict of a done plan or review turn.
    default Optional<PlanVerdict> verdict() {
        return this instanceof Done(var s, Verdict(var v)) ? Optional.of(v) : Optional.empty();
    }

    /// The structured-output schema codex (`--output-schema`) and claude (`--json-schema`) get for a turn: envelope-verdict.schema.json or envelope-report.schema.json, with the verdict sub-schema taken from plan-verdict.schema.json (the `"$plan-verdict.schema.json"` placeholder), so the two never drift.
    static String schema(Expect expect) throws java.io.IOException {
        var verdict = Json.parse(xr.cli.Env.resource("plan-verdict.schema.json"));
        return Json.render(inline(Json.parse(xr.cli.Env.resource(expect.schema())), verdict));
    }

    private static Json inline(Json j, Json verdict) {
        return switch (j) {
            case Json.Str(var s) when s.equals("$plan-verdict.schema.json") -> verdict;
            case Json.Obj(var fields) -> {
                var out = new LinkedHashMap<String, Json>();
                fields.forEach((k, v) -> out.put(k, inline(v, verdict)));
                yield new Json.Obj(out);
            }
            case Json.Arr(var items) -> new Json.Arr(items.stream().map(i -> inline(i, verdict)).toList());
            default -> j;
        };
    }

    /// An answer as read: a valid envelope, or the reason it is malformed.
    sealed interface Reading {
        record Valid(Envelope envelope) implements Reading {}

        record Malformed(String error) implements Reading {}
    }

    /// The final answer of a turn, from its structured output when the harness returned one, else from its final text.
    static Reading read(xr.session.TurnResult result, Expect expect) {
        try {
            return new Reading.Valid(parse(result.finalText(), result.structured(), expect));
        } catch (MalformedEnvelope e) {
            return new Reading.Malformed(e.getMessage());
        }
    }

    /// A final answer as text, or the harness's structured output when it returned one (which wins).
    static Envelope parse(String text, Optional<Json> structured, Expect expect) {
        if (structured.isPresent()) {
            if (!(structured.get() instanceof Json.Obj o)) throw new MalformedEnvelope("the structured output is not an object");
            return fromJson(o, expect);
        }
        Json.Obj obj;
        try {
            obj = PlanVerdict.answerObject(text);
        } catch (MalformedVerdict e) {
            throw new MalformedEnvelope(e.getMessage());
        }
        return fromJson(obj, expect);
    }

    static Envelope parse(String text, Expect expect) {
        return parse(text, Optional.empty(), expect);
    }

    static Envelope fromJson(Json.Obj o, Expect expect) {
        if (o.get("status") == null) {
            if (expect != Expect.VERDICT) throw new MalformedEnvelope("no 'status': an impl or chore turn ends with an envelope");
            try {
                var v = PlanVerdict.fromJson(o);
                return new Done(v.summary(), new Verdict(v));
            } catch (MalformedVerdict e) {
                throw new MalformedEnvelope("no 'status', and not a bare verdict either: " + e.getMessage());
            }
        }
        for (var key : o.fields().keySet()) {
            if (!FIELDS.contains(key)) throw new MalformedEnvelope("the envelope has a field the schema does not allow: '" + key + "'");
        }
        var statusKey = string(o, "status").orElseThrow(() -> new MalformedEnvelope("field 'status' is not a string"));
        var status = Status.of(statusKey).orElseThrow(() -> new MalformedEnvelope("unknown status '" + statusKey + "'"));
        var summary = string(o, "summary").orElseThrow(() -> new MalformedEnvelope("field 'summary' is missing or not a string"));
        var verdict = present(o, "verdict");
        var questions = present(o, "questions");
        var blocked = present(o, "blocked");
        var report = present(o, "report");
        if (verdict.isPresent() && (expect != Expect.VERDICT || status != Status.DONE)) {
            throw new MalformedEnvelope(expect != Expect.VERDICT ? "a verdict on an impl or chore turn" : "a verdict with status " + status.key());
        }
        if (report.isPresent() && (expect != Expect.REPORT || !(status == Status.DONE || status == Status.FAILED))) {
            throw new MalformedEnvelope(expect != Expect.REPORT ? "a report on a plan or review turn" : "a report with status " + status.key());
        }
        if (questions.isPresent() && status != Status.QUESTION) throw new MalformedEnvelope("questions with status " + status.key());
        if (blocked.isPresent() && status != Status.BLOCKED) throw new MalformedEnvelope("'blocked' with status " + status.key());
        return switch (status) {
            case DONE -> new Done(summary, switch (expect) {
                case VERDICT -> new Verdict(verdictOf(verdict.orElseThrow(() -> new MalformedEnvelope("status done with no verdict"))));
                case REPORT -> report(report.orElseThrow(() -> new MalformedEnvelope("status done with no report")));
            });
            case QUESTION -> new Question(summary, questions(questions.orElseThrow(() -> new MalformedEnvelope("status question with no questions"))));
            case BLOCKED -> new Blocked(summary, blocker(blocked.orElseThrow(() -> new MalformedEnvelope("status blocked with no 'blocked'"))));
            case FAILED -> new Failed(summary, report.map(Envelope::report));
        };
    }

    private static PlanVerdict verdictOf(Json j) {
        if (!(j instanceof Json.Obj v)) throw new MalformedEnvelope("'verdict' is not an object");
        try {
            return PlanVerdict.fromJson(v);
        } catch (MalformedVerdict e) {
            throw new MalformedEnvelope("verdict: " + e.getMessage());
        }
    }

    private static Report report(Json j) {
        if (!(j instanceof Json.Obj r)) throw new MalformedEnvelope("'report' is not an object");
        only(r, List.of("files_modified", "report_path"), "report");
        if (!(r.get("files_modified") instanceof Json.Arr(List<Json> items))) throw new MalformedEnvelope("report.files_modified is missing or not an array");
        var files = new ArrayList<String>();
        for (var i : items) {
            if (!(i instanceof Json.Str(var s))) throw new MalformedEnvelope("report.files_modified holds a non-string");
            files.add(s);
        }
        return new Report(files, nullableString(r, "report_path", "report.report_path"));
    }

    private static List<Ask> questions(Json j) {
        if (!(j instanceof Json.Arr(List<Json> items))) throw new MalformedEnvelope("'questions' is not an array");
        var out = new ArrayList<Ask>();
        for (var item : items) {
            if (!(item instanceof Json.Obj q)) throw new MalformedEnvelope("a question is not an object");
            only(q, List.of("id", "question", "options", "blocks"), "a question");
            var id = new QuestionId(string(q, "id").orElseThrow(() -> new MalformedEnvelope("a question has no string id")));
            var text = string(q, "question").orElseThrow(() -> new MalformedEnvelope("question " + id + " has no text"));
            var options = new ArrayList<String>();
            switch (q.get("options")) {
                case null -> { }
                case Json.Null n -> { }
                case Json.Arr(List<Json> opts) -> {
                    for (var opt : opts) {
                        if (!(opt instanceof Json.Str(var s))) throw new MalformedEnvelope("question " + id + " has a non-string option");
                        options.add(s);
                    }
                }
                default -> throw new MalformedEnvelope("question " + id + ": options is not an array");
            }
            out.add(new Ask(id, text, options, nullableString(q, "blocks", "question " + id + " blocks")));
        }
        return out;
    }

    private static Blocker blocker(Json j) {
        if (!(j instanceof Json.Obj b)) throw new MalformedEnvelope("'blocked' is not an object");
        only(b, List.of("reason", "detail"), "blocked");
        var key = string(b, "reason").orElseThrow(() -> new MalformedEnvelope("blocked.reason is missing"));
        var reason = Reason.of(key).orElseThrow(() -> new MalformedEnvelope("unknown blocked.reason '" + key + "'"));
        return new Blocker(reason, string(b, "detail").orElseThrow(() -> new MalformedEnvelope("blocked.detail is missing")));
    }

    /// A key that is there and not null.
    private static Optional<Json> present(Json.Obj o, String key) {
        var v = o.get(key);
        return v == null || v instanceof Json.Null ? Optional.empty() : Optional.of(v);
    }

    private static Optional<String> string(Json.Obj o, String key) {
        return o.get(key) instanceof Json.Str(var s) ? Optional.of(s) : Optional.empty();
    }

    private static Optional<String> nullableString(Json.Obj o, String key, String what) {
        return switch (o.get(key)) {
            case null -> Optional.empty();
            case Json.Null n -> Optional.empty();
            case Json.Str(var s) -> Optional.of(s);
            default -> throw new MalformedEnvelope(what + " is not a string");
        };
    }

    private static void only(Json.Obj o, List<String> allowed, String what) {
        for (var key : o.fields().keySet()) {
            if (!allowed.contains(key)) throw new MalformedEnvelope(what + " has a field the schema does not allow: '" + key + "'");
        }
    }

    /// The envelope as JSON, every top-level key present, in schema order; what `turn-<n>-envelope.json` holds.
    static Map<String, Object> toJson(Envelope e) {
        var m = new LinkedHashMap<String, Object>();
        m.put("status", e.status().key());
        m.put("summary", e.summary());
        m.put("verdict", e.verdict().map(v -> (Object) PlanVerdict.toJson(v)).orElse(null));
        m.put("questions", e instanceof Question q ? q.questions().stream().map(a -> {
            var am = new LinkedHashMap<String, Object>();
            am.put("id", a.id().value());
            am.put("question", a.question());
            am.put("options", a.options());
            am.put("blocks", a.blocks().orElse(null));
            return am;
        }).toList() : null);
        m.put("blocked", e instanceof Blocked(var s, var b) ? Map.of("reason", b.reason().key(), "detail", b.detail()) : null);
        Optional<Report> report = switch (e) {
            case Done(var s, Report r) -> Optional.of(r);
            case Failed f -> f.report();
            default -> Optional.empty();
        };
        m.put("report", report.map(r -> {
            var rm = new LinkedHashMap<String, Object>();
            rm.put("files_modified", r.filesModified());
            rm.put("report_path", r.reportPath().orElse(null));
            return rm;
        }).orElse(null));
        return m;
    }
}
