package xr.session;

import xr.cli.ExitCode;
import xr.envelope.Envelope;
import xr.harness.HarnessName;
import xr.plan.PlanVerdict;
import xr.state.History;
import xr.state.TurnStatus;

import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/// What a settled turn means to the orchestrator: its exit code (one table for `xr wait` and the foreground commands, README, Exit codes), a one-paragraph description and its JSON form.
public final class Outcomes {
    private Outcomes() {}

    /// The exit code of a terminal turn (or a stalled one).
    public static int exitCode(History h, Review r, Turn t, boolean stalled) {
        if (stalled) return ExitCode.STALLED.code;
        return switch (t.phase()) {
            case LOST, CANCELLED, LEGACY -> ExitCode.LOST.code;
            case ENDED -> t.origin() instanceof Turn.Origin.Legacy ? legacyExit(h, r, t) : switch (t.end().orElseThrow().status()) {
                case DONE -> r.kind() instanceof Kind.Plan || r.kind() instanceof Kind.Review
                        ? h.verdict(r.id(), t.n()).flatMap(xr.state.Event.Verdict::valid).map(v -> PlanVerdict.exitCode(v).code).orElse(ExitCode.MALFORMED.code)
                        : ExitCode.OK.code;
                case QUESTION -> ExitCode.QUESTION.code;
                case BLOCKED -> ExitCode.WORKER_BLOCKED.code;
                case FAILED, LAUNCH_FAILED, HARNESS_FAILED -> ExitCode.FAILED.code;
                case MALFORMED -> ExitCode.MALFORMED.code;
                case TIMEOUT -> ExitCode.TIMED_OUT.code;
            };
            case LAUNCHED, RUNNING, CANCELLING -> throw new IllegalStateException("turn " + t.n() + " of " + r.id() + " is not settled");
        };
    }

    /// A turn that ended before units: a plan round as `xr plan` exited then, anything else with the harness's code.
    static int legacyExit(History h, Review r, Turn t) {
        var exit = t.end().orElseThrow().exit();
        if (!(r.kind() instanceof Kind.Plan)) return exit;
        if (exit != 0) return ExitCode.FAILED.code;
        return h.verdict(r.id(), t.n()).map(v -> v.valid().map(pv -> PlanVerdict.exitCode(pv).code).orElse(ExitCode.MALFORMED.code)).orElse(ExitCode.OK.code);
    }

    /// The envelope the turn ended with, when it saved one.
    public static Optional<Envelope> envelope(Review r, Turn t) {
        var path = t.end().flatMap(xr.state.Event.End::envelope);
        if (path.isEmpty() || !Files.isRegularFile(path.get())) return Optional.empty();
        try {
            return Optional.of(Envelope.parse(Files.readString(path.get()), r.kind().expect()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /// Whether xr sees the worker's progress: harnesses that stream their turn log. zcode writes one final object and agy reports no progress, so their turns are bounded only by max-time.
    public static boolean streams(Review r) {
        var h = r.harness().id();
        return h == HarnessName.CLAUDE || h == HarnessName.CODEX || h == HarnessName.OMP || h == HarnessName.FAKE;
    }

    /// `Session <id> (<title>) <reason>.`, then the summary, the open questions or the findings, and the command to run next.
    public static String describe(History h, Review r, Turn t, boolean stalled, Duration stall) {
        var lines = new ArrayList<String>();
        var envelope = envelope(r, t);
        lines.add("Session " + r.id() + " (" + r.title() + ") " + reason(h, r, t, stalled, stall, envelope) + ".");
        envelope.ifPresent(e -> lines.add("  " + e.summary()));
        switch (envelope.orElse(null)) {
            case Envelope.Question q -> q.questions().forEach(a -> lines.add("  " + a.id() + ": " + a.question()
                    + (a.options().isEmpty() ? "" : "  [" + String.join(" | ", a.options()) + "]") + a.blocks().map(b -> "  (blocks: " + b + ")").orElse("")));
            case Envelope.Blocked b -> lines.add("  " + b.blocker().reason().key() + ": " + b.blocker().detail());
            case null, default -> { }
        }
        if (!stalled && t.phase() == Turn.Phase.ENDED) {
            h.verdict(r.id(), t.n()).flatMap(xr.state.Event.Verdict::valid).ifPresent(v -> {
                lines.add("  verdict " + v.decision() + ": " + v.summary());
                v.findings().forEach(f -> lines.add("  " + f.id() + " " + f.severity().key() + ": " + f.claim()));
            });
        }
        next(h, r, t, stalled, envelope).ifPresent(n -> lines.add("next: " + n));
        return String.join("\n", lines);
    }

    static String reason(History h, Review r, Turn t, boolean stalled, Duration stall, Optional<Envelope> envelope) {
        if (stalled) return "has stalled: its log has not grown for " + stall.toSeconds() + "s";
        return switch (t.phase()) {
            case LOST -> "was lost: its unit stopped with no end" + t.progress().lost().flatMap(l -> l.result()).map(x -> " (systemd result " + x + ")").orElse("");
            case CANCELLED -> "was cancelled";
            case LEGACY -> "died (a turn started before units, whose process is gone)";
            case LAUNCHED, RUNNING, CANCELLING -> "is " + t.phase().key();
            case ENDED -> {
                var end = t.end().orElseThrow();
                if (t.origin() instanceof Turn.Origin.Legacy) yield "ended with exit " + end.exit();
                yield switch (end.status()) {
                    case DONE -> h.verdict(r.id(), t.n()).flatMap(xr.state.Event.Verdict::valid)
                            .map(v -> (r.kind() instanceof Kind.Plan ? "ended its plan round: " : "ended its review: ") + v.decision()).orElse("is done");
                    case QUESTION -> envelope.map(e -> "asked " + ((Envelope.Question) e).questions().size() + " question(s)").orElse("asked questions");
                    case BLOCKED -> "is blocked";
                    case FAILED -> end.exit() != 0 ? "failed (harness exit " + end.exit() + ")"
                            : envelope.filter(e -> e.status() == Envelope.Status.DONE).isPresent() ? "failed its verification" : "failed";
                    case HARNESS_FAILED -> "failed before its harness really started (exit " + end.exit() + ")";
                    case LAUNCH_FAILED -> "could not be launched (systemd-run exit " + end.exit() + ")";
                    case MALFORMED -> "ended with a malformed envelope";
                    case TIMEOUT -> "hit its time limit";
                };
            }
        };
    }

    static Optional<String> next(History h, Review r, Turn t, boolean stalled, Optional<Envelope> envelope) {
        if (stalled) return Optional.of("xr status " + r.id() + ", or xr cancel " + r.id());
        if (r.harness().id() == HarnessName.CC_SUBAGENT) return Optional.empty(); // a recorded subagent report: the orchestrator answers the subagent itself
        return switch (t.phase()) {
            case LOST -> Optional.of((t.progress().harnessExit().isPresent() ? "xr recover --finish " + r.id() + ", or " : "") + "xr recover --resume " + r.id());
            case CANCELLED -> Optional.of("xr recover --resume " + r.id());
            case ENDED -> {
                var status = t.end().orElseThrow().status();
                if (t.origin() instanceof Turn.Origin.Unit && status == TurnStatus.QUESTION && envelope.orElse(null) instanceof Envelope.Question q) {
                    yield Optional.of("xr reply " + r.id() + " " + String.join(" ", q.questions().stream().map(a -> a.id() + "=<answer>").toList()));
                }
                var open = h.openFindings(r.id());
                if ((r.kind() instanceof Kind.Plan || r.kind() instanceof Kind.Review) && !open.isEmpty()) {
                    yield Optional.of("xr ask " + r.id() + " @<file with ## Dispositions for " + String.join(", ", open.stream().map(Object::toString).toList()) + ">");
                }
                yield Optional.empty();
            }
            default -> Optional.empty();
        };
    }

    /// The `--json` object of one wait target.
    public static Map<String, Object> json(History h, Review r, Turn t, boolean settled, boolean stalled) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", r.id().value());
        m.put("turn", t.n().value());
        m.put("state", stalled ? "stalled" : t.phase().key());
        m.put("status", t.stateKey());
        m.put("exit", settled ? exitCode(h, r, t, stalled) : null);
        var envelope = envelope(r, t);
        m.put("summary", envelope.map(Envelope::summary).orElse(null));
        m.put("questions", envelope.orElse(null) instanceof Envelope.Question q ? q.questions().stream().map(a -> {
            var am = new LinkedHashMap<String, Object>();
            am.put("id", a.id().value());
            am.put("question", a.question());
            am.put("options", a.options());
            am.put("blocks", a.blocks().orElse(null));
            return am;
        }).toList() : null);
        m.put("verdict", h.verdict(r.id(), t.n()).filter(v -> t.phase() == Turn.Phase.ENDED).map(v -> v.valid().<Object>map(PlanVerdict::toJson).orElse("MALFORMED")).orElse(null));
        m.put("unit", t.unit().orElse(null));
        m.put("progress", streams(r) ? "streamed" : "unobserved");
        return m;
    }

    /// The questions of a turn that ended with status question.
    public static List<Envelope.Ask> questions(Review r, Turn t) {
        return envelope(r, t).orElse(null) instanceof Envelope.Question q ? q.questions() : List.of();
    }
}
