package xr.state;

import xr.harness.ChoreHarness;
import xr.harness.HarnessName;
import xr.harness.SessionHarness;
import xr.ide.Ide;
import xr.json.Json;
import xr.model.Effort;
import xr.plan.Disposition;
import xr.plan.EvidenceCheck;
import xr.plan.Finding;
import xr.plan.FindingId;
import xr.plan.MalformedVerdict;
import xr.plan.PlanSpec;
import xr.plan.PlanVerdict;
import xr.session.Kind;

import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/// Reads and writes the lines of reviews.jsonl: the one place that knows the JSON shape of an [Event].
///
/// Reading accepts every shape xr has written: `addDirs` as a comma-separated string (before 2026-10-25), a turn-1 start with no `ide` (auto) or no `kind` (review), the dropped plan-loop fields `loop` and `maxRounds`, verdicts with no `ts` or no `evidenceCheck`, and ends with no `status`. A `start` with an `invocation` is the supervisor's start of a launched turn ([Event.Started]); one without is a legacy start ([Event.Start]). Start, end, dispositions and label events ignore fields they do not know; a verdict must match plan-verdict.schema.json plus the event fields. Anything else is an [IllegalArgumentException] that names the problem, and the caller skips the line (see [History#read]).
public final class EventCodec {
    private EventCodec() {}

    static final Set<String> VERDICT_EVENT_FIELDS = Set.of("ev", "id", "turn", "ts", "planSha256");
    static final Set<String> FINDING_EVENT_FIELDS = Set.of("evidenceCheck");

    /// The events of one line of the log, in order: one event, or the events of a `batch` line (one decision of several events, see [StateLog]). A batch with any event that does not parse contributes none.
    public static List<Event> parseLine(String line) {
        if (!(Json.tryParse(line).orElse(null) instanceof Json.Obj o)) throw new IllegalArgumentException("not a JSON object");
        if (!"batch".equals(o.str("ev"))) return List.of(parse(o));
        if (!(o.get("events") instanceof Json.Arr(List<Json> items)) || items.isEmpty()) throw new IllegalArgumentException("a batch holds no events");
        var out = new ArrayList<Event>();
        for (var item : items) {
            if (!(item instanceof Json.Obj e)) throw new IllegalArgumentException("a batch holds a non-object");
            if ("batch".equals(e.str("ev"))) throw new IllegalArgumentException("a batch inside a batch");
            out.add(parse(e));
        }
        return List.copyOf(out);
    }

    /// The line of one decision: the event itself, or a batch of several.
    public static String renderLine(List<Event> events) {
        if (events.isEmpty()) throw new IllegalArgumentException("a decision with no events");
        if (events.size() == 1) return render(events.getFirst());
        var m = new LinkedHashMap<String, Object>();
        m.put("ev", "batch");
        m.put("events", events.stream().map(EventCodec::toJson).toList());
        return Json.write(m);
    }

    /// One event line of the log.
    public static Event parse(String line) {
        if (!(Json.tryParse(line).orElse(null) instanceof Json.Obj o)) throw new IllegalArgumentException("not a JSON object");
        return parse(o);
    }

    public static Event parse(Json.Obj o) {
        var ev = str(o, "ev");
        try {
            return switch (ev) {
                case "start" -> o.get("invocation") != null ? started(o) : start(o);
                case "ownership" -> new Event.Ownership(id(o), str(o, "action"), str(o, "owner"), longNum(o, "generation"),
                        str(o, "lineage"), str(o, "transfer"), str(o, "from"), str(o, "to"), longNum(o, "expected"));
                case "end" -> new Event.End(id(o), turn(o), instant(o, "ts"), integer(o, "exit"), optStr(o, "session").map(SessionId::new),
                        optStr(o, "status").map(s -> TurnStatus.of(s).orElseThrow(() -> new IllegalArgumentException("unknown end status '" + s + "'"))),
                        optStr(o, "envelope").map(Path::of), o.get("recovered") instanceof Json.Bool(var b) && b);
                case "launch" -> launch(o);
                case "harness-exit" -> new Event.HarnessExit(id(o), turn(o), instant(o, "ts"), integer(o, "exit"), o.get("killed") instanceof Json.Bool(var b) && b);
                case "lost" -> new Event.Lost(id(o), turn(o), instant(o, "ts"), optStr(o, "result"),
                        o.get("execMainStatus") == null ? Optional.empty() : Optional.of(integer(o, "execMainStatus")));
                case "cancel" -> new Event.Cancel(id(o), turn(o), instant(o, "ts"));
                case "answer" -> answer(o);
                case "breaker-reset" -> new Event.BreakerReset(id(o), instant(o, "ts"));
                case "verdict" -> verdict(o);
                case "dispositions" -> dispositions(o);
                case "label" -> label(o);
                default -> throw new IllegalArgumentException("unknown event '" + ev + "'");
            };
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("bad timestamp: " + e.getParsedString());
        }
    }

    public static String render(Event e) {
        return Json.write(toJson(e));
    }

    /// The fields of an event in the order xr writes them.
    public static Map<String, Object> toJson(Event e) {
        var m = new LinkedHashMap<String, Object>();
        switch (e) {
            case Event.Ownership o -> {
                head(m, "ownership", o.id(), Optional.empty());
                m.put("action", o.action());
                m.put("owner", o.owner());
                m.put("generation", o.generation());
                m.put("lineage", o.lineage());
                m.put("transfer", o.transfer());
                m.put("from", o.from());
                m.put("to", o.to());
                m.put("expected", o.expected());
            }
            case Event.Start s -> {
                head(m, "start", s.id(), Optional.of(s.turn()));
                m.put("ts", s.ts().toString());
                m.put("pid", s.pid());
                s.pidStart().ifPresent(t -> m.put("pidStart", t.toString()));
                m.put("log", s.log().toString());
                s.addDirs().ifPresent(d -> m.put("addDirs", d.stream().map(Path::toString).toList()));
                putSettings(m, s.settings());
                s.opening().ifPresent(o -> putOpening(m, o));
            }
            case Event.Launch l -> {
                head(m, "launch", l.id(), Optional.of(l.turn()));
                m.put("ts", l.ts().toString());
                m.put("unit", l.unit());
                m.put("spec", l.spec().toString());
                m.put("specSha256", l.specSha256());
                l.idem().ifPresent(i -> m.put("idem", idem(i)));
                l.harnessSession().ifPresent(s -> m.put("harnessSession", s.value()));
                m.put("addDirs", l.addDirs().stream().map(Path::toString).toList());
                putSettings(m, l.settings());
                l.opening().ifPresent(o -> putOpening(m, o));
                l.orchestrator().ifPresent(s -> m.put("orchestrator", s));
            }
            case Event.Started s -> {
                head(m, "start", s.id(), Optional.of(s.turn()));
                m.put("ts", s.ts().toString());
                m.put("pid", s.pid());
                m.put("invocation", s.invocation());
                m.put("log", s.log().toString());
            }
            case Event.HarnessExit x -> {
                head(m, "harness-exit", x.id(), Optional.of(x.turn()));
                m.put("ts", x.ts().toString());
                m.put("exit", x.exit());
                m.put("killed", x.killed());
            }
            case Event.End end -> {
                head(m, "end", end.id(), Optional.of(end.turn()));
                m.put("ts", end.ts().toString());
                end.recordedStatus().ifPresent(s -> m.put("status", s.key()));
                m.put("exit", end.exit());
                end.session().ifPresent(s -> m.put("session", s.value()));
                end.envelope().ifPresent(p -> m.put("envelope", p.toString()));
                if (end.recovered()) m.put("recovered", true);
            }
            case Event.Lost l -> {
                head(m, "lost", l.id(), Optional.of(l.turn()));
                m.put("ts", l.ts().toString());
                l.result().ifPresent(r -> m.put("result", r));
                l.execMainStatus().ifPresent(s -> m.put("execMainStatus", s));
            }
            case Event.Cancel c -> {
                head(m, "cancel", c.id(), Optional.of(c.turn()));
                m.put("ts", c.ts().toString());
            }
            case Event.Answer a -> {
                head(m, "answer", a.id(), Optional.of(a.turn()));
                m.put("ts", a.ts().toString());
                m.put("answers", a.answers().stream().map(i -> {
                    var im = new LinkedHashMap<String, Object>();
                    im.put("id", i.question().value());
                    im.put("text", i.text());
                    return im;
                }).toList());
                a.idem().ifPresent(i -> m.put("idem", idem(i)));
            }
            case Event.BreakerReset b -> {
                head(m, "breaker-reset", b.id(), Optional.empty());
                m.put("ts", b.ts().toString());
            }
            case Event.Verdict v -> {
                head(m, "verdict", v.id(), Optional.of(v.turn()));
                v.ts().ifPresent(t -> m.put("ts", t.toString()));
                switch (v.outcome()) {
                    case Event.Outcome.Valid(var verdict, var checks) -> {
                        var json = PlanVerdict.toJson(verdict);
                        json.put("findings", verdict.findings().stream().map(f -> {
                            var fm = PlanVerdict.toJson(f);
                            var check = checks.get(f.id());
                            if (check != null) fm.put("evidenceCheck", check.key());
                            return fm;
                        }).toList());
                        m.putAll(json);
                    }
                    case Event.Outcome.Malformed(var error) -> {
                        m.put("verdict", Event.MALFORMED);
                        m.put("error", error);
                    }
                }
                v.planSha256().ifPresent(s -> m.put("planSha256", s));
            }
            case Event.Dispositions d -> {
                head(m, "dispositions", d.id(), Optional.of(d.turn()));
                m.put("items", d.items().stream().map(i -> {
                    var im = new LinkedHashMap<String, Object>();
                    im.put("id", i.id().value());
                    im.put("resolution", i.resolution().key());
                    im.put("reason", i.reason());
                    return im;
                }).toList());
            }
            case Event.Label l -> {
                head(m, "label", l.id(), Optional.empty());
                m.put("ts", l.ts().toString());
                m.put("source", l.source().key());
                m.put("items", l.items().stream().map(i -> {
                    var im = new LinkedHashMap<String, Object>();
                    im.put("id", i.id().value());
                    im.put("label", i.label().key());
                    im.put("basis", i.basis().key());
                    return im;
                }).toList());
            }
        }
        return m;
    }

    private static void putSettings(Map<String, Object> m, Event.TurnSettings settings) {
        if (settings instanceof Event.TurnSettings.Agent(var thinking, var ide)) {
            m.put("thinking", thinking.key());
            m.put("ide", ide.key());
        }
    }

    private static void putOpening(Map<String, Object> m, Event.Opening o) {
        m.put("model", o.model());
        m.put("project", o.project().toString());
        m.put("title", o.title());
        m.put("runDir", o.runDir().toString());
        m.put("kind", o.kind().key());
        m.put("harness", o.kind().harness().name());
        if (o.kind() instanceof Kind.Plan p) m.put("plan", p.spec().path().toString());
        if (o.kind().fullAccess()) m.put("access", Kind.Access.FULL.key());
    }

    private static Map<String, Object> idem(Event.Idem i) {
        var m = new LinkedHashMap<String, Object>();
        m.put("key", i.key());
        m.put("identity", i.identity());
        return m;
    }

    private static void head(Map<String, Object> m, String ev, ReviewId id, Optional<TurnNo> turn) {
        m.put("ev", ev);
        m.put("id", id.value());
        turn.ifPresent(t -> m.put("turn", t.value()));
    }

    /// The settings of a turn and, for turn 1, the opening of its session, as a start or a launch carries them.
    record Head(Event.TurnSettings settings, Optional<Event.Opening> opening) {}

    private static Event.Start start(Json.Obj o) {
        var turn = turn(o);
        var head = head(o, turn);
        return new Event.Start(id(o), turn, instant(o, "ts"), longNum(o, "pid"), optStr(o, "pidStart").map(Instant::parse), path(o, "log"), addDirs(o),
                head.settings(), head.opening());
    }

    private static Event.Launch launch(Json.Obj o) {
        var turn = turn(o);
        var head = head(o, turn);
        Optional<Event.Idem> idem = o.get("idem") instanceof Json.Obj i ? Optional.of(new Event.Idem(str(i, "key"), str(i, "identity"))) : Optional.empty();
        return new Event.Launch(id(o), turn, instant(o, "ts"), str(o, "unit"), path(o, "spec"), str(o, "specSha256"), idem,
                optStr(o, "harnessSession").map(SessionId::new), head.settings(), addDirs(o).orElse(List.of()), head.opening(), optStr(o, "orchestrator"));
    }

    private static Event.Started started(Json.Obj o) {
        return new Event.Started(id(o), turn(o), instant(o, "ts"), longNum(o, "pid"), str(o, "invocation"), path(o, "log"));
    }

    private static Event.Answer answer(Json.Obj o) {
        var items = new ArrayList<Event.AnswerItem>();
        for (var item : objects(o, "answers")) {
            try {
                items.add(new Event.AnswerItem(new xr.envelope.Envelope.QuestionId(str(item, "id")), str(item, "text")));
            } catch (xr.envelope.MalformedEnvelope e) {
                throw new IllegalArgumentException(e.getMessage());
            }
        }
        Optional<Event.Idem> idem = o.get("idem") instanceof Json.Obj i ? Optional.of(new Event.Idem(str(i, "key"), str(i, "identity"))) : Optional.empty();
        return new Event.Answer(id(o), turn(o), instant(o, "ts"), items, idem);
    }

    private static Head head(Json.Obj o, TurnNo turn) {
        var thinking = optStr(o, "thinking").map(t -> Effort.of(t).orElseThrow(() -> new IllegalArgumentException("unknown thinking level '" + t + "'")));
        var ide = optStr(o, "ide").map(EventCodec::ide);
        Optional<Event.Opening> opening = Optional.empty();
        Event.TurnSettings settings;
        if (turn.isFirst()) {
            var name = optStr(o, "kind").map(k -> Kind.Name.of(k).orElseThrow(() -> new IllegalArgumentException("unknown kind '" + k + "'")))
                    .orElse(Kind.Name.REVIEW);
            var harness = optStr(o, "harness").map(h -> HarnessName.of(h).orElseThrow(() -> new IllegalArgumentException("unknown harness '" + h + "'")));
            Kind kind;
            if (name == Kind.Name.CHORE) {
                var h = harness.orElse(HarnessName.AGY);
                if (!(h.harness() instanceof ChoreHarness ch)) throw new IllegalArgumentException("a chore runs in agy, not " + h.key());
                if (thinking.isPresent() || ide.isPresent()) throw new IllegalArgumentException("a chore turn has no thinking or ide");
                kind = new Kind.Chore(ch);
                settings = new Event.TurnSettings.Chore();
            } else {
                var h = harness.orElseThrow(() -> new IllegalArgumentException("the start of an agent session names no harness"));
                if (!(h.harness() instanceof SessionHarness sh)) throw new IllegalArgumentException(h.key() + " runs chores, not " + name.key() + " sessions");
                var mode = ide.orElse(Ide.AUTO);
                kind = Kind.agent(name, sh, mode, optStr(o, "plan").map(p -> new PlanSpec(Path.of(p))), optStr(o, "access").map(EventCodec::access).orElse(Kind.Access.EDIT));
                settings = new Event.TurnSettings.Agent(thinking.orElseThrow(() -> new IllegalArgumentException("an agent turn names no thinking level")), mode);
            }
            opening = Optional.of(new Event.Opening(kind, str(o, "model"), path(o, "project"), str(o, "title"), path(o, "runDir")));
        } else if (thinking.isPresent()) {
            settings = new Event.TurnSettings.Agent(thinking.get(), ide.orElseThrow(() -> new IllegalArgumentException("an agent turn names no ide mode")));
        } else if (ide.isPresent()) {
            throw new IllegalArgumentException("an agent turn names no thinking level");
        } else {
            settings = new Event.TurnSettings.Chore();
        }
        return new Head(settings, opening);
    }

    /// Absent in edit sessions and in every event written before `--access` existed.
    private static Kind.Access access(String key) {
        return Arrays.stream(Kind.Access.values()).filter(a -> a.key().equals(key)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown access '" + key + "'"));
    }

    private static Ide ide(String key) {
        return Arrays.stream(Ide.values()).filter(i -> i.key().equals(key)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown ide mode '" + key + "'"));
    }

    /// A JSON array, or a comma-separated string in events written before 2026-10-25. Empty when the event has none.
    static Optional<List<Path>> addDirs(Json.Obj o) {
        return switch (o.get("addDirs")) {
            case Json.Arr(List<Json> items) -> {
                var out = new ArrayList<Path>();
                for (var i : items) {
                    if (!(i instanceof Json.Str(var p))) throw new IllegalArgumentException("addDirs holds a non-string");
                    out.add(Path.of(p));
                }
                yield Optional.of(List.copyOf(out));
            }
            case Json.Str(var s) -> Optional.of(s.isEmpty() ? List.of() : Arrays.stream(s.split(",")).map(Path::of).toList());
            case null -> Optional.empty();
            default -> throw new IllegalArgumentException("addDirs is neither an array nor a string");
        };
    }

    private static Event.Verdict verdict(Json.Obj o) {
        var verdict = str(o, "verdict");
        var ts = optStr(o, "ts").map(Instant::parse);
        var sha = optStr(o, "planSha256");
        if (verdict.equals(Event.MALFORMED)) {
            return new Event.Verdict(id(o), turn(o), ts, new Event.Outcome.Malformed(str(o, "error")), sha);
        }
        PlanVerdict parsed;
        try {
            parsed = PlanVerdict.fromJson(o, VERDICT_EVENT_FIELDS, FINDING_EVENT_FIELDS);
        } catch (MalformedVerdict e) {
            throw new IllegalArgumentException("verdict: " + e.getMessage());
        }
        var checks = new LinkedHashMap<FindingId, EvidenceCheck.Result>();
        if (o.get("findings") instanceof Json.Arr(List<Json> items)) {
            for (var item : items) {
                var f = (Json.Obj) item;
                var key = optStr(f, "evidenceCheck");
                if (key.isPresent()) {
                    checks.put(new FindingId(f.str("id")), EvidenceCheck.Result.of(key.get())
                            .orElseThrow(() -> new IllegalArgumentException("unknown evidenceCheck '" + key.get() + "'")));
                }
            }
        }
        return new Event.Verdict(id(o), turn(o), ts, new Event.Outcome.Valid(parsed, checks), sha);
    }

    private static Event.Dispositions dispositions(Json.Obj o) {
        var out = new ArrayList<Disposition>();
        for (var item : objects(o, "items")) {
            var key = str(item, "resolution");
            out.add(new Disposition(new FindingId(str(item, "id")),
                    Disposition.Resolution.of(key).orElseThrow(() -> new IllegalArgumentException("unknown resolution '" + key + "'")), str(item, "reason")));
        }
        return new Event.Dispositions(id(o), turn(o), out);
    }

    private static Event.Label label(Json.Obj o) {
        var source = str(o, "source");
        AgentRef agent;
        try {
            agent = AgentRef.parse(source);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("label source '" + source + "' is not <harness>:<model>");
        }
        var out = new ArrayList<Event.LabelItem>();
        for (var item : objects(o, "items")) {
            var label = str(item, "label");
            var basis = str(item, "basis");
            out.add(new Event.LabelItem(new FindingId(str(item, "id")),
                    Event.Judgement.of(label).orElseThrow(() -> new IllegalArgumentException("unknown label '" + label + "'")),
                    Event.Basis.of(basis).orElseThrow(() -> new IllegalArgumentException("unknown basis '" + basis + "'"))));
        }
        return new Event.Label(id(o), instant(o, "ts"), agent, out);
    }

    private static List<Json.Obj> objects(Json.Obj o, String key) {
        if (!(o.get(key) instanceof Json.Arr(List<Json> items))) throw new IllegalArgumentException("field '" + key + "' is missing or not an array");
        var out = new ArrayList<Json.Obj>();
        for (var i : items) {
            if (!(i instanceof Json.Obj obj)) throw new IllegalArgumentException("an item of '" + key + "' is not an object");
            out.add(obj);
        }
        return out;
    }

    private static ReviewId id(Json.Obj o) {
        return new ReviewId(str(o, "id"));
    }

    private static TurnNo turn(Json.Obj o) {
        return new TurnNo(integer(o, "turn"));
    }

    private static String str(Json.Obj o, String key) {
        var s = o.str(key);
        if (s == null) throw new IllegalArgumentException("missing or non-string field '" + key + "'");
        return s;
    }

    private static Optional<String> optStr(Json.Obj o, String key) {
        return switch (o.get(key)) {
            case null -> Optional.empty();
            case Json.Str(var s) -> Optional.of(s);
            default -> throw new IllegalArgumentException("field '" + key + "' is not a string");
        };
    }

    private static Path path(Json.Obj o, String key) {
        return Path.of(str(o, key));
    }

    private static Instant instant(Json.Obj o, String key) {
        return Instant.parse(str(o, key));
    }

    private static long longNum(Json.Obj o, String key) {
        if (!(o.get(key) instanceof Json.Num(var d)) || d != Math.rint(d) || Math.abs(d) > 1e15) {
            throw new IllegalArgumentException("missing or non-integer field '" + key + "'");
        }
        return (long) d;
    }

    private static int integer(Json.Obj o, String key) {
        var n = longNum(o, key);
        if (n != (int) n) throw new IllegalArgumentException("field '" + key + "' is out of range");
        return (int) n;
    }
}
