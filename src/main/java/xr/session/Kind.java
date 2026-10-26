package xr.session;

import xr.harness.Agy;
import xr.harness.Harness;
import xr.harness.SessionHarness;
import xr.Xr;
import xr.ide.Ide;
import xr.plan.PlanSpec;

import java.time.Duration;

/// What a session does. An agent session (review, impl, plan) runs in omp, codex or claude with an IDE mode; a chore runs in agy without one. The kind fixes the nudge template, the default time limit and whether the session may edit the project.
public sealed interface Kind {
    sealed interface Agent extends Kind {
        SessionHarness harness();

        Ide ide();

        Agent withIde(Ide ide);
    }

    /// Read-only by instruction (nudge.md).
    record Review(SessionHarness harness, Ide ide) implements Agent {
        public Agent withIde(Ide mode) {
            return new Review(harness, mode);
        }
    }

    /// May edit the project, never commits (nudge-impl.md).
    record Impl(SessionHarness harness, Ide ide) implements Agent {
        public Agent withIde(Ide mode) {
            return new Impl(harness, mode);
        }
    }

    /// Read-only; every turn ends with a verdict (nudge-plan.md, see [xr.plan.PlanRounds#planRound]).
    record Plan(SessionHarness harness, Ide ide, PlanSpec spec) implements Agent {
        public Agent withIde(Ide mode) {
            return new Plan(harness, mode, spec);
        }
    }

    /// A mechanical change in agy that xr verifies itself (nudge-chore.md, see [xr.chore.Chore#verify]).
    record Chore() implements Kind {}

    /// The kind as state and output name it.
    default String key() {
        return switch (this) {
            case Review r -> "review";
            case Impl i -> "impl";
            case Plan p -> "plan";
            case Chore c -> "chore";
        };
    }

    default Harness harness() {
        return switch (this) {
            case Agent a -> a.harness();
            case Chore c -> new Agy();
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
            case Impl i -> "nudge-impl.md";
            case Plan p -> "nudge-plan.md";
            case Chore c -> "nudge-chore.md";
        };
    }

    /// Whether the session may change files in the project.
    default boolean edits() {
        return this instanceof Impl || this instanceof Chore;
    }
}
