package xr.state;

import xr.cli.Flags;
import xr.cli.UserError;
import xr.session.Reviews;

import java.io.IOException;
import java.util.Optional;

/// Ownership decisions share the turn log and its process-wide state lock.
public final class Ownership {
    private Ownership() {}

    public static Optional<Event.Ownership> current(History h, ReviewId id) {
        return h.events().stream().filter(e -> e instanceof Event.Ownership o && o.id().equals(id))
                .map(Event.Ownership.class::cast).reduce((a, b) -> b);
    }

    private static String env(String key) {
        var value = System.getenv(key);
        return value == null ? "" : value.strip();
    }

    private static long generation(String value) {
        try {
            long n = Long.parseLong(value);
            if (n < 1 || n >= 1_000_000_000_000_000L) throw new NumberFormatException();
            return n;
        } catch (NumberFormatException e) {
            throw new UserError("generation must be a positive integer below 1000000000000000");
        }
    }

    public static Optional<Event.Ownership> opening(ReviewId id) {
        var owner = env("XR_OWNER");
        var gen = env("XR_GENERATION");
        var lineage = env("XR_LINEAGE");
        if (owner.isEmpty() && gen.isEmpty() && lineage.isEmpty()) return Optional.empty();
        if (owner.isEmpty() || (!gen.isEmpty() && generation(gen) != 1))
            throw new UserError("owned launch requires XR_OWNER and optional XR_GENERATION=1");
        if (lineage.isEmpty()) lineage = owner;
        return Optional.of(new Event.Ownership(id, "open", owner, 1, lineage, "", "", "", 0));
    }

    public static void require(History h, ReviewId id) {
        var ownership = current(h, id);
        if (ownership.isEmpty()) return;
        var o = ownership.get();
        if (o.action().equals("prepare") || o.action().equals("finalize"))
            throw new UserError("session " + id + " is fenced by transfer " + o.transfer());
        if (!o.owner().equals(env("XR_OWNER")) || !Long.toString(o.generation()).equals(env("XR_GENERATION")))
            throw new UserError("stale or missing XR_OWNER/XR_GENERATION for " + id);
    }

    /// All transition operations are compare-and-set decisions, recorded and forced under the state lock.
    public static void command(Flags f) throws IOException, InterruptedException {
        if (f.positional().size() != 2) throw new UserError("usage: xr transfer prepare|abort|finalize|release|adopt <id> --transfer <id> --owner <old> --generation <n> --to <new>");
        var action = f.positional().getFirst();
        var transfer = f.required("transfer", "unique transfer ID");
        var from = f.required("owner", "expected owner");
        var to = f.required("to", "successor owner");
        var expected = generation(f.required("generation", "expected generation"));
        if (transfer.isBlank() || from.isBlank() || to.isBlank() || from.equals(to)) throw new UserError("transfer, owner and distinct successor must be nonempty");
        Reviews.LOG.transaction(tx -> {
            var h = tx.history();
            var id = xr.cli.Invocations.resolved(h.find(Optional.of(f.positional().getLast()))).id();
            var previous = current(h, id);
            var matching = h.events().stream().filter(e -> e instanceof Event.Ownership o && o.id().equals(id) && o.transfer().equals(transfer))
                    .map(Event.Ownership.class::cast).toList();
            if (matching.stream().anyMatch(o -> !o.from().equals(from) || !o.to().equals(to) || o.expected() != expected))
                throw new UserError("transfer ID already used with different arguments");
            if (matching.stream().anyMatch(o -> o.action().equals(action))) {
                if (action.equals("adopt") && matching.stream().anyMatch(o -> !o.lineage().equals(f.required("lineage", "immutable workflow lineage"))))
                    throw new UserError("adoption lineage differs from the recorded decision");
                if (action.equals("prepare") && !previous.map(o -> o.action().equals("prepare") && o.transfer().equals(transfer)).orElse(false))
                    throw new UserError("transfer is no longer prepared");
                return null;
            }
            if (action.equals("adopt")) {
                if (previous.isPresent() || expected != 1) throw new UserError("adoption requires an unowned session and generation 1");
                var lineage = f.required("lineage", "immutable workflow lineage");
                if (lineage.isBlank()) throw new UserError("lineage must not be empty");
                tx.append(new Event.Ownership(id, action, to, 1, lineage, transfer, from, to, expected));
                return null;
            }
            var o = previous.orElseThrow(() -> new UserError("session is not owned; use explicit adopt"));
            switch (action) {
                case "prepare" -> {
                    if (h.find(id).latest().phase() == xr.session.Turn.Phase.CANCELLING)
                        throw new UserError("cancel is still in progress; finish cancellation before preparing transfer");
                    if (!matching.isEmpty() || o.action().equals("prepare") || o.action().equals("finalize") || !o.owner().equals(from) || o.generation() != expected)
                        throw new UserError("owner, generation or transfer state changed");
                    tx.append(new Event.Ownership(id, action, from, expected, o.lineage(), transfer, from, to, expected));
                }
                case "abort", "finalize" -> {
                    if (!o.action().equals("prepare") || !o.transfer().equals(transfer)) throw new UserError("transfer is not prepared");
                    tx.append(new Event.Ownership(id, action, action.equals("abort") ? from : to,
                            action.equals("abort") ? expected : expected + 1, o.lineage(), transfer, from, to, expected));
                }
                case "release" -> {
                    if (!o.action().equals("finalize") || !o.transfer().equals(transfer)) throw new UserError("transfer is not finalized");
                    tx.append(new Event.Ownership(id, action, to, expected + 1, o.lineage(), transfer, from, to, expected));
                }
                default -> throw new UserError("unknown transfer action: " + action);
            }
            return null;
        });
    }
}
