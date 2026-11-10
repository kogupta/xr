package xr.cli;

import xr.friction.Friction;
import xr.friction.FrictionKind;
import xr.friction.FrictionLog;
import xr.friction.Health;
import xr.json.Json;
import xr.session.Reviews;
import xr.state.ReviewId;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/// `xr friction add|resolve`, `xr health`, and the friction [xr.Xr#main] records for a command that exits 2 or 70.
public final class Frictions {
    private Frictions() {}

    /// The verbs whose first positional argument is a session id.
    static final Set<String> SESSION_VERBS = Set.of("ask", "reply", "wait", "cancel", "status", "result", "tail", "label", "run-turn");

    /// How long after xr's own usage error, breaker trip or refused reply a `friction add --kind cli-usage` from the same orchestrator is taken to be the same failure.
    static final Duration SAME_FAILURE = Duration.ofMinutes(2);

    /// Records a command that exited 2 or 70. Never throws: friction never changes the command's outcome.
    public static void commandFailed(String[] args, FrictionKind kind, Optional<String> session, String message) {
        try {
            var verb = args.length == 0 ? "(none)" : args[0];
            var named = verb.equals("recover") ? flag(args, "resume").or(() -> flag(args, "finish"))
                    : SESSION_VERBS.contains(verb) ? firstPositional(args) : Optional.<String>empty();
            var target = session.or(() -> named);
            var log = FrictionLog.of(Reviews.LOG);
            var detail = verb + ": " + Friction.shortDetail(message);
            var h = Reviews.LOG.readQuietly();
            var id = target.flatMap(t -> known(h, t.contains(":") ? t.substring(0, t.lastIndexOf(':')) : t));
            if (id.isPresent()) {
                log.record(FrictionLog.about(h, id.get(), turnOf(args, target.get(), verb), kind, detail));
                return;
            }
            var model = flag(args, "model");
            var harness = model.filter(m -> m.contains(":")).map(m -> m.substring(0, m.indexOf(':'))).or(() -> flag(args, "harness"));
            log.record(Friction.Occurred.of(Instant.now(), kind, Friction.Source.XR, harness, model.map(m -> m.contains(":") ? m.substring(m.indexOf(':') + 1) : m),
                    Optional.empty(), Optional.empty(), FrictionLog.orchestrator(), detail));
        } catch (Exception | StackOverflowError e) {
            // best effort
        }
    }

    /// The session with this id, when the log has it.
    static Optional<ReviewId> known(String id) {
        try {
            return known(Reviews.LOG.readQuietly(), id);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /// The session `id` names in `h` (`last` included), when it has one.
    static Optional<ReviewId> known(xr.state.History h, String id) {
        try {
            return Optional.of(h.find(Optional.of(id)).id());
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /// The turn a failed command named: `<id>:<turn>`, `--turn N`, or run-turn's second argument.
    static Optional<xr.state.TurnNo> turnOf(String[] args, String target, String verb) {
        try {
            if (target.contains(":")) return Optional.of(Args.turnNumber(target.substring(target.lastIndexOf(':') + 1)));
            var flagged = flag(args, "turn");
            if (flagged.isPresent()) return Optional.of(Args.turnNumber(flagged.get()));
            if (verb.equals("run-turn") && args.length > 2) return Optional.of(Args.turnNumber(args[2]));
        } catch (RuntimeException e) {
            // a malformed turn number is the usage error itself
        }
        return Optional.empty();
    }

    /// The first argument after the verb that is neither a flag nor a flag's value, read as [Flags] reads them: `--x=v`, a switch, or `--x v`.
    static Optional<String> firstPositional(String[] args) {
        for (int i = 1; i < args.length; i++) {
            var a = args[i];
            if (!a.startsWith("--") || a.length() == 2) return Optional.of(a);
            if (!a.contains("=") && !Flags.SWITCHES.contains(a.substring(2))) i++;
        }
        return Optional.empty();
    }

    /// The value of `--name v` or `--name=v` as typed.
    static Optional<String> flag(String[] args, String name) {
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--" + name) && i + 1 < args.length) return Optional.of(args[i + 1]);
            if (args[i].startsWith("--" + name + "=")) return Optional.of(args[i].substring(name.length() + 3));
        }
        return Optional.empty();
    }

    /// `xr friction add --kind <k> --detail <text> [--session <id>]` and `xr friction resolve <fingerprint> --commit <sha> [--note <text>]`.
    public static int friction(List<String> rest) throws Exception {
        if (rest.isEmpty()) throw new UserError(USAGE);
        var verb = rest.getFirst();
        var tail = rest.subList(1, rest.size());
        return switch (verb) {
            case "add" -> add(Flags.parse(tail, "kind", "detail", "session"));
            case "resolve" -> resolve(Flags.parse(tail, "commit", "note"));
            default -> throw new UserError(USAGE);
        };
    }

    static final String USAGE = "usage: xr friction add --kind guard-denial|cli-usage|retried-launch --detail <text> [--session <id>]\n"
            + "       xr friction resolve <fingerprint> --commit <sha> [--note <text>]";

    /// One occurrence the Claude Code side saw, about `--session` when the log has that session. A `cli-usage` within [#SAME_FAILURE] of a usage error, breaker trip or refused reply xr recorded for the same orchestrator is that failure, so it is not recorded again; prints `recorded <fingerprint>` or `covered <fingerprint>`.
    static int add(Flags f) throws Exception {
        if (!f.positional().isEmpty()) throw new UserError(USAGE);
        var key = f.required("kind", "guard-denial, cli-usage or retried-launch");
        var kind = FrictionKind.of(key).filter(k -> k.external).orElseThrow(() -> new UserError("--kind takes guard-denial, cli-usage or retried-launch; got: " + key));
        var detail = f.required("detail", "what happened, one line");
        if (detail.isBlank()) throw new UserError("--detail is empty");
        var session = f.get("session").flatMap(Frictions::known); // an id the log does not have is left out, not refused
        var log = FrictionLog.of(Reviews.LOG);
        var now = Instant.now();
        var base = session.isPresent() ? FrictionLog.about(Reviews.LOG.readQuietly(), session.get(), Optional.empty(), kind, detail)
                : Friction.Occurred.of(now, kind, Friction.Source.XR, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), FrictionLog.orchestrator(), detail);
        var o = new Friction.Occurred(base.ts(), kind, Friction.Source.BRIDGE, base.harness(), base.model(), base.session(), base.turn(), base.orchestrator(), base.detail(),
                base.fingerprint());
        var recorded = log.record(o, read -> kind == FrictionKind.CLI_USAGE && o.orchestrator().isPresent() && read.occurrences().stream().anyMatch(x ->
                x.source() == Friction.Source.XR && x.orchestrator().equals(o.orchestrator()) && Set.of(FrictionKind.USAGE_ERROR, FrictionKind.BREAKER_TRIP,
                        FrictionKind.REPLY_REFUSED).contains(x.kind()) && !x.ts().isBefore(now.minus(SAME_FAILURE))));
        IO.println((recorded ? "recorded " : "covered ") + o.fingerprint());
        return ExitCode.OK.code;
    }

    static int resolve(Flags f) throws Exception {
        if (f.positional().size() != 1) throw new UserError(USAGE);
        var fingerprint = f.positional().getFirst();
        var commit = f.required("commit", "the commit that fixed it");
        var log = FrictionLog.of(Reviews.LOG);
        if (log.read().occurrences().stream().noneMatch(o -> o.fingerprint().equals(fingerprint)) && !fingerprint.startsWith(FrictionKind.UNANSWERED_QUESTION.key() + "-")) {
            throw new UserError("no friction with fingerprint " + fingerprint + "; see xr health");
        }
        Friction.Resolved r;
        try {
            r = new Friction.Resolved(Instant.now(), fingerprint, commit, f.get("note").filter(n -> !n.isBlank()));
        } catch (IllegalArgumentException e) {
            throw new UserError(e.getMessage());
        }
        log.resolve(r);
        IO.println("resolved " + fingerprint + " by " + commit);
        return ExitCode.OK.code;
    }

    /// `xr health [--days 7] [--json]`.
    public static int health(Flags f) throws Exception {
        if (!f.positional().isEmpty()) throw new UserError("usage: xr health [--days 7] [--json]");
        int days;
        try {
            days = Integer.parseInt(f.get("days").orElse("7"));
        } catch (NumberFormatException e) {
            throw new UserError("--days takes a whole number of days: " + f.get("days").orElseThrow());
        }
        if (days < 1 || days > 3650) throw new UserError("--days takes 1 to 3650");
        var report = Health.of(Reviews.LOG.readQuietly(), FrictionLog.of(Reviews.LOG).read(), Instant.now(), Duration.ofDays(days));
        if (f.get("json").isPresent()) IO.println(Json.write(report.json()));
        else report.print();
        return ExitCode.OK.code;
    }
}
