package xr.session;

import xr.cli.UserError;
import xr.harness.Agy;
import xr.harness.ChoreHarness;
import xr.harness.Harness;
import xr.harness.SessionHarness;
import xr.ide.Ide;
import xr.plan.PlanSpec;

import java.time.Duration;

/// What a session does. Agent sessions run in omp, codex, claude or zcode; agy runs impl sessions and chores. The kind fixes the nudge template, the default time limit and whether the session may edit the project.
public sealed interface Kind {
    sealed interface Agent extends Kind {
        SessionHarness harness();

        Ide ide();

        Agent withIde(Ide ide);
    }

    /// A mode the harness refuses is a usage error here, in the one place every agent kind is built (flags, `xr ask --ide`, the event log).
    private static void check(SessionHarness harness, Ide ide) {
        java.util.Objects.requireNonNull(harness, "harness");
        java.util.Objects.requireNonNull(ide, "ide");
        harness.refuses(ide).ifPresent(why -> {
            throw new UserError(why);
        });
    }

    /// Read-only by instruction (nudge.md).
    record Review(SessionHarness harness, Ide ide) implements Agent {
        public Review {
            if (harness instanceof Agy) throw new UserError("agy runs implementation sessions and chores");
            check(harness, ide);
        }

        public Agent withIde(Ide mode) {
            return new Review(harness, mode);
        }
    }

    /// May edit the project; with [Access#EDIT] never commits (nudge-impl.md), with [Access#FULL] may also run any command and commit on the current branch (nudge-impl-full.md).
    record Impl(SessionHarness harness, Ide ide, Access access) implements Agent {
        public Impl {
            check(harness, ide);
            java.util.Objects.requireNonNull(access, "access");
            if (harness instanceof Agy && access == Access.FULL) throw new UserError("--access full is not supported by agy");
            // strict takes the shell away (omp) or leaves the facade as the only search (claude); full access is a shell with every command
            if (access == Access.FULL && ide == Ide.STRICT) throw new UserError("--access full needs the shell that --ide strict takes away; use --ide require");
        }

        public Impl(SessionHarness harness, Ide ide) {
            this(harness, ide, Access.EDIT);
        }

        public Agent withIde(Ide mode) {
            return new Impl(harness, mode, access);
        }
    }

    /// `xr impl --access edit|full`: edit (the default) changes files and runs the brief's build; full also runs any command (builds, Docker, local servers) and commits on the current branch. Stored in the session's opening event only when full.
    enum Access {
        EDIT, FULL;

        public static Access parse(String value) {
            return switch (value) {
                case "edit" -> EDIT;
                case "full" -> FULL;
                default -> throw new UserError("unknown --access '" + value + "'; valid: edit, full");
            };
        }

        public String key() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /// Read-only; every turn ends with a verdict (nudge-plan.md, see [xr.plan.PlanRounds#planRound]).
    record Plan(SessionHarness harness, Ide ide, PlanSpec spec) implements Agent {
        public Plan {
            if (harness instanceof Agy) throw new UserError("agy runs implementation sessions and chores");
            check(harness, ide);
            java.util.Objects.requireNonNull(spec, "spec");
        }

        public Agent withIde(Ide mode) {
            return new Plan(harness, mode, spec);
        }
    }

    /// A mechanical change in agy that xr verifies itself (nudge-chore.md, see [xr.chore.Chore#verify]). Tests run chores in the fake harness.
    record Chore(ChoreHarness harness) implements Kind {
        public Chore {
            java.util.Objects.requireNonNull(harness, "harness");
        }

        public Chore() {
            this(new Agy());
        }
    }

    /// The kind names as state, output and the CLI spell them.
    enum Name {
        REVIEW, IMPL, PLAN, CHORE;

        public String key() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        public static java.util.Optional<Name> of(String key) {
            return java.util.Arrays.stream(values()).filter(n -> n.key().equals(key)).findFirst();
        }
    }

    default Name name() {
        return switch (this) {
            case Review r -> Name.REVIEW;
            case Impl i -> Name.IMPL;
            case Plan p -> Name.PLAN;
            case Chore c -> Name.CHORE;
        };
    }

    /// The kind as state and output name it.
    default String key() {
        return name().key();
    }

    /// The agent kind of this name. A chore is not an agent kind, a plan needs its plan file, and only an impl session takes full access.
    static Agent agent(Name name, SessionHarness harness, Ide ide, java.util.Optional<PlanSpec> plan, Access access) {
        if (access == Access.FULL && name != Name.IMPL) throw new IllegalArgumentException("a " + name.key() + " session has no full access");
        return switch (name) {
            case REVIEW -> new Review(harness, ide);
            case IMPL -> new Impl(harness, ide, access);
            case PLAN -> new Plan(harness, ide, plan.orElseThrow(() -> new IllegalArgumentException("a plan session needs its plan file")));
            case CHORE -> throw new IllegalArgumentException("a chore is not an agent session");
        };
    }

    default Harness harness() {
        return switch (this) {
            case Agent a -> a.harness();
            case Chore c -> c.harness();
        };
    }

    default Duration defaultMaxTime() {
        return switch (this) {
            case Impl i -> Duration.ofMinutes(90);
            case Chore c -> Duration.ofMinutes(30);
            case Review r -> Duration.ofMinutes(45);
            case Plan p -> Duration.ofMinutes(45);
        };
    }

    default String nudge() {
        return switch (this) {
            case Review r -> "nudge.md";
            case Impl i -> switch (i.access()) {
                case EDIT -> "nudge-impl.md";
                case FULL -> "nudge-impl-full.md";
            };
            case Plan p -> "nudge-plan.md";
            case Chore c -> "nudge-chore.md";
        };
    }

    /// What a done turn of this kind delivers in its envelope: plan and review turns a verdict, impl and chore turns a report.
    default xr.envelope.Envelope.Expect expect() {
        return switch (this) {
            case Review r -> xr.envelope.Envelope.Expect.VERDICT;
            case Plan p -> xr.envelope.Envelope.Expect.VERDICT;
            case Impl i -> xr.envelope.Envelope.Expect.REPORT;
            case Chore c -> xr.envelope.Envelope.Expect.REPORT;
        };
    }

    /// Whether the session may change files in the project.
    default boolean edits() {
        return this instanceof Impl || this instanceof Chore;
    }

    /// Whether the session is an impl session with `--access full`.
    default boolean fullAccess() {
        return this instanceof Impl i && i.access() == Access.FULL;
    }
}
