package xr.cli;

import xr.Xr;
import xr.json.Json;
import xr.session.Review;
import xr.session.Reviews;
import xr.state.ReviewId;
import xr.state.TurnNo;

import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;

import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE;

/// Best-effort CLI accounting, separate from the event log xr replays for state.
public final class Invocations {
    private static Invocations current;

    private final Instant ts = Instant.now();
    private final long started = System.nanoTime();
    private final String verb;
    private final List<String> flags = new ArrayList<>();
    private final LinkedHashSet<String> targets = new LinkedHashSet<>();
    private int positional;
    private boolean written;

    private Invocations(String[] args) {
        verb = args.length == 0 ? "" : Xr.VERBS.contains(args[0]) ? args[0] : "unknown";
        for (int i = 1; i < args.length; i++) {
            var arg = args[i];
            if (arg.equals("-h")) flags.add("h");
            else if (arg.startsWith("--") && arg.length() > 2) {
                var eq = arg.indexOf('=');
                var name = arg.substring(2, eq < 0 ? arg.length() : eq);
                flags.add(name);
                if (eq < 0 && !name.equals("help") && !Flags.SWITCHES.contains(name) && i + 1 < args.length) i++;
            } else positional++;
        }
    }

    public static Invocations begin(String[] args) {
        var invocation = new Invocations(args);
        current = invocation;
        if (!invocation.verb.equals("run-turn")) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> invocation.write("terminated"), "xr-invocation"));
        }
        return invocation;
    }

    public static void target(ReviewId id, TurnNo turn) {
        var invocation = current;
        if (invocation != null) invocation.addTarget(id + ":" + turn);
    }

    public static Review resolved(Review review) {
        target(review.id(), review.latest().n());
        return review;
    }

    private synchronized void addTarget(String target) {
        targets.add(target);
    }

    public void finish(int exit) {
        write(exit);
    }

    private synchronized void write(Object exit) {
        if (written || verb.equals("run-turn")) return;
        written = true;
        try {
            var line = new LinkedHashMap<String, Object>();
            line.put("ts", ts.toString());
            line.put("verb", verb);
            line.put("flags", flags);
            line.put("positional", positional);
            line.put("targets", List.copyOf(targets));
            line.put("exit", exit);
            line.put("ms", (System.nanoTime() - started) / 1_000_000);
            for (var entry : List.of("orchestrator", "owner", "caller")) {
                var name = switch (entry) {
                    case "orchestrator" -> "CLAUDE_CODE_SESSION_ID";
                    case "owner" -> "XR_OWNER";
                    default -> "XR_CALLER";
                };
                var value = System.getenv(name);
                if (value != null && !value.isBlank()) line.put(entry, value);
            }
            Files.createDirectories(Reviews.STATE);
            Files.writeString(Reviews.STATE.resolve("invocations.jsonl"), Json.write(line) + "\n", CREATE, APPEND);
        } catch (Exception ignored) {
            // Accounting must never change the command's result.
        }
    }
}
