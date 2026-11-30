package xr;

import xr.cli.ExitCode;
import xr.cli.Flags;
import xr.cli.Frictions;
import xr.cli.Invocations;
import xr.cli.Profiles;
import xr.cli.Record;
import xr.cli.Templates;
import xr.cli.Turns;
import xr.cli.UserError;
import xr.friction.FrictionKind;
import xr.harness.AgyModels;
import xr.model.ModelCache;
import xr.session.Kind;

import java.util.List;
import java.util.Optional;

import static xr.cli.Commands.*;

/// xr: drive a single reviewer or implementation session (omp, codex, claude, zcode or agy for impl only) from one-shot shell calls.
///
/// Every launch requires an explicit, validated model and thinking level; nothing defaults. State is an append-only event log (${XDG_STATE_HOME:-~/.local/state}/xr/reviews.jsonl) plus one omp JSON event log per turn.
public final class Xr {
    /// Dispatch verbs and help spellings safe to record in the invocation log.
    public static final List<String> VERBS = List.of("models", "preflight", "facade", "start", "impl", "plan", "chore", "tail", "template", "profiles",
            "agy-models", "ask", "reply", "wait", "cancel", "recover", "run-turn", "status", "result", "list", "transfer", "record", "envelope-check", "plan-check",
            "label", "calib", "friction", "health", "help", "--help", "-h");

    public static void main(String[] args) throws Exception {
        var invocation = Invocations.begin(args);
        int exit = execute(args);
        invocation.finish(exit);
        System.exit(exit);
    }

    private static int execute(String[] args) {
        if (args.length == 0) {
            usage();
            return ExitCode.USAGE.code;
        }
        var rest = List.of(args).subList(1, args.length);
        try {
            if (args[0].equals("help") || args[0].equals("--help") || args[0].equals("-h")) {
                if (rest.isEmpty()) usage();
                else if (args[0].equals("help") && rest.size() == 1) usage(rest.getFirst());
                else throw new UserError("usage: xr help [<verb>]");
                return ExitCode.OK.code;
            }
            if (Flags.helpRequested(rest)) {
                usage(args[0]);
                return ExitCode.OK.code;
            }
            switch (args[0]) {
                case "models" -> models(Flags.parse(rest, "harness", "refresh"));
                case "preflight" -> preflight(Flags.parse(rest, "project"));
                case "facade" -> { return facade(Flags.parse(rest, "project")); }
                case "start" -> { return start(Flags.parse(rest, SESSION_FLAGS), Kind.Name.REVIEW); }
                case "impl" -> { return start(Flags.parse(rest, SESSION_FLAGS, "access"), Kind.Name.IMPL); }
                case "plan" -> { return start(Flags.parse(rest, SESSION_FLAGS, "plan"), Kind.Name.PLAN); }
                case "chore" -> { return chore(Flags.parse(rest, "model", "profile", "project", "title", "max-time", "detach", "json", "idem")); }
                case "tail" -> tail(Flags.parse(rest, "limit"));
                case "template" -> {
                    if (rest.isEmpty()) {
                        System.err.println(Templates.USAGE);
                        return ExitCode.USAGE.code;
                    }
                    Templates.print(Flags.parse(rest, "kind", "plan", "title"));
                }
                case "profiles" -> Profiles.list(Flags.parse(rest, "json"));
                case "agy-models" -> {
                    if (Flags.parse(rest, "refresh").get("refresh").isPresent()) ModelCache.expire("agy");
                    AgyModels.load().forEach(System.out::println);
                }
                case "ask" -> { return ask(Flags.parse(rest, "thinking", "profile", "add-dir", "max-time", "ide", "detach", "json", "idem", "reset-breaker")); }
                case "reply" -> { return Turns.reply(Flags.parse(rest, "turn", "max-time", "detach", "json", "idem", "reset-breaker")); }
                case "wait" -> { return Turns.wait(Flags.parse(rest, "for", "any", "all", "timeout", "json")); }
                case "cancel" -> { return Turns.cancel(Flags.parse(rest)); }
                case "recover" -> { return Turns.recover(Flags.parse(rest, "finish", "resume", "max-time", "detach", "json", "idem", "reset-breaker")); }
                case "run-turn" -> { return Turns.runTurn(Flags.parse(rest)); }
                case "status" -> status(Flags.parse(rest));
                case "result" -> result(Flags.parse(rest, "turn", "json"));
                case "list" -> list(Flags.parse(rest, "json", "orchestrator", "owner", "attention"));
                case "transfer" -> xr.state.Ownership.command(Flags.parse(rest, "transfer", "owner", "generation", "to", "lineage"));
                case "record" -> { return Record.record(Flags.parse(rest, "harness", "model", "thinking", "kind", "title", "project", "plan", "agent")); }
                case "envelope-check" -> { return envelopeCheck(Flags.parse(rest, "kind")); }
                case "plan-check" -> { return planCheck(Flags.parse(rest, "write")); }
                case "label" -> label(Flags.parse(rest, "source"));
                case "calib" -> calib(Flags.parse(rest, "outcome"));
                case "friction" -> { return Frictions.friction(rest); }
                case "health" -> { return Frictions.health(Flags.parse(rest, "days", "json")); }
                default -> {
                    usage();
                    Frictions.commandFailed(args, FrictionKind.USAGE_ERROR, Optional.empty(), "unknown command");
                    return ExitCode.USAGE.code;
                }
            }
            return ExitCode.OK.code;
        } catch (UserError e) {
            System.err.println("xr: " + e.getMessage());
            Frictions.commandFailed(args, e.friction(), e.session(), e.getMessage());
            return ExitCode.USAGE.code;
        } catch (Exception | StackOverflowError e) {
            System.err.println("xr: internal error: " + e);
            e.printStackTrace();
            Frictions.commandFailed(args, FrictionKind.INTERNAL_ERROR, Optional.empty(), "internal error: " + e + java.util.Arrays.stream(e.getStackTrace())
                    .filter(s -> s.getClassName().startsWith("xr.")).findFirst().map(s -> " at " + s).orElse(""));
            return ExitCode.INTERNAL_ERROR.code;
        }
    }
}
