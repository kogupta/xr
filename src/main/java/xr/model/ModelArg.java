package xr.model;

import xr.cli.UserError;
import xr.harness.Agy;
import xr.harness.ChoreHarness;
import xr.harness.Fake;
import xr.harness.HarnessName;
import xr.harness.Omp;
import xr.harness.SessionHarness;

import java.util.Optional;

/// `--model` as typed: `<harness>:<model>` names the harness, a bare id (`provider/id`) names none. A colon after the first slash is part of the id.
public sealed interface ModelArg {
    String model();

    record Bare(String model) implements ModelArg {
        public Bare {
            if (model == null || model.isBlank()) throw new UserError("--model needs a model id");
        }
    }

    record Prefixed(HarnessName harness, String model) implements ModelArg {
        public Prefixed {
            java.util.Objects.requireNonNull(harness, "harness");
            if (model == null || model.isBlank()) throw new UserError("--model " + harness.key() + ": needs a model id after the colon");
        }
    }

    /// A session's harness with the model id it runs.
    record ForSession(SessionHarness harness, String model) {}

    static ModelArg parse(String arg) {
        var colon = arg.indexOf(':');
        var slash = arg.indexOf('/');
        if (colon < 0 || (slash >= 0 && slash < colon)) return new Bare(arg);
        return new Prefixed(HarnessName.parse(arg.substring(0, colon)), arg.substring(colon + 1));
    }

    default Optional<HarnessName> prefix() {
        return switch (this) {
            case Bare b -> Optional.empty();
            case Prefixed p -> Optional.of(p.harness());
        };
    }

    /// The harness and model of an agent session: a bare id runs in omp; agy is available for impl only (checked by the session kind).
    static ForSession forSession(String arg) {
        var parsed = parse(arg);
        SessionHarness harness = switch (parsed) {
            case Bare b -> new Omp();
            case Prefixed p -> SessionHarness.named(p.harness().key());
        };
        if (harness instanceof Fake) Fake.check();
        if (harness instanceof xr.harness.CcSubagent) {
            throw new UserError("cc-subagent sessions are recorded with xr record, not launched; pick an omp, codex, claude, zcode or agy (impl only) model");
        }
        return new ForSession(harness, parsed.model());
    }

    /// A chore's harness with the model it runs.
    record ForChore(ChoreHarness harness, String model) {}

    /// The agy model of a chore: a prefix must be `agy:` (or `fake:` in tests).
    static ForChore forChore(String arg) {
        var parsed = parse(arg);
        if (parsed instanceof Prefixed(var h, var m) && h == HarnessName.FAKE) {
            Fake.check();
            return new ForChore(new Fake(), m);
        }
        if (parsed instanceof Prefixed(var h, var m) && h != HarnessName.AGY) {
            throw new UserError("--model " + h.key() + ":" + m + " does not match this command; it takes agy: or a bare id");
        }
        return new ForChore(new Agy(), parsed.model());
    }
}
