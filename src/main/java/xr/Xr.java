package xr;

import xr.cli.Committee;
import xr.cli.ExitCode;
import xr.cli.Flags;
import xr.cli.Frictions;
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

/// xr: drive a single reviewer or implementation session (omp, codex, claude or zcode) from one-shot shell calls.
///
/// Every launch requires an explicit, validated model and thinking level; nothing defaults. State is an append-only event log (${XDG_STATE_HOME:-~/.local/state}/xr/reviews.jsonl) plus one omp JSON event log per turn.
public final class Xr {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            usage();
            System.exit(ExitCode.USAGE.code);
        }
        var rest = List.of(args).subList(1, args.length);
        try {
            switch (args[0]) {
                case "models" -> models(Flags.parse(rest, "harness", "refresh"));
                case "preflight" -> preflight(Flags.parse(rest, "project"));
                case "facade" -> System.exit(facade(Flags.parse(rest, "project")));
                case "start" -> System.exit(start(Flags.parse(rest, SESSION_FLAGS), Kind.Name.REVIEW));
                case "impl" -> System.exit(start(Flags.parse(rest, SESSION_FLAGS, "access"), Kind.Name.IMPL));
                case "plan" -> System.exit(start(Flags.parse(rest, SESSION_FLAGS, "plan"), Kind.Name.PLAN));
                case "chore" -> System.exit(chore(Flags.parse(rest, "model", "profile", "project", "title", "max-time", "detach", "json", "idem")));
                case "committee" -> System.exit(Committee.run(Flags.parse(rest, "profiles", "project", "plan", "title", "add-dir", "max-time", "ide")));
                case "tail" -> tail(Flags.parse(rest, "limit"));
                case "template" -> {
                    if (rest.isEmpty()) {
                        System.err.println(Templates.USAGE);
                        System.exit(ExitCode.USAGE.code);
                    }
                    Templates.print(Flags.parse(rest, "kind", "plan", "title"));
                }
                case "profiles" -> Profiles.list(Flags.parse(rest, "json"));
                case "agy-models" -> {
                    if (Flags.parse(rest, "refresh").get("refresh").isPresent()) ModelCache.expire("agy");
                    AgyModels.load().forEach(System.out::println);
                }
                case "ask" -> System.exit(ask(Flags.parse(rest, "thinking", "profile", "add-dir", "max-time", "ide", "detach", "json", "idem", "reset-breaker")));
                case "reply" -> System.exit(Turns.reply(Flags.parse(rest, "turn", "max-time", "detach", "json", "idem", "reset-breaker")));
                case "wait" -> System.exit(Turns.wait(Flags.parse(rest, "for", "any", "all", "timeout", "stall", "json")));
                case "cancel" -> System.exit(Turns.cancel(Flags.parse(rest)));
                case "recover" -> System.exit(Turns.recover(Flags.parse(rest, "finish", "resume", "max-time", "detach", "json", "idem", "reset-breaker")));
                case "run-turn" -> System.exit(Turns.runTurn(Flags.parse(rest)));
                case "status" -> status(Flags.parse(rest));
                case "result" -> result(Flags.parse(rest, "turn", "json"));
                case "list" -> list(Flags.parse(rest, "json", "orchestrator", "owner", "attention"));
                case "transfer" -> xr.state.Ownership.command(Flags.parse(rest, "transfer", "owner", "generation", "to", "lineage"));
                case "record" -> System.exit(Record.record(Flags.parse(rest, "harness", "model", "thinking", "kind", "title", "project", "plan", "agent")));
                case "verdict-check" -> System.exit(verdictCheck(Flags.parse(rest)));
                case "envelope-check" -> System.exit(envelopeCheck(Flags.parse(rest, "kind")));
                case "label" -> label(Flags.parse(rest, "source"));
                case "calib" -> calib(Flags.parse(rest, "outcome"));
                case "friction" -> System.exit(Frictions.friction(rest));
                case "health" -> System.exit(Frictions.health(Flags.parse(rest, "days", "json")));
                default -> {
                    usage();
                    Frictions.commandFailed(args, FrictionKind.USAGE_ERROR, Optional.empty(), "unknown command");
                    System.exit(ExitCode.USAGE.code);
                }
            }
        } catch (UserError e) {
            System.err.println("xr: " + e.getMessage());
            Frictions.commandFailed(args, e.friction(), e.session(), e.getMessage());
            System.exit(ExitCode.USAGE.code);
        } catch (Exception | StackOverflowError e) {
            System.err.println("xr: internal error: " + e);
            e.printStackTrace();
            Frictions.commandFailed(args, FrictionKind.INTERNAL_ERROR, Optional.empty(), "internal error: " + e + java.util.Arrays.stream(e.getStackTrace())
                    .filter(s -> s.getClassName().startsWith("xr.")).findFirst().map(s -> " at " + s).orElse(""));
            System.exit(ExitCode.INTERNAL_ERROR.code);
        }
    }
}
