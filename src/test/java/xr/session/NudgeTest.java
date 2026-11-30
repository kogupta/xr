package xr.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import xr.harness.Agy;
import xr.harness.Omp;
import xr.ide.Ide;
import xr.plan.PlanSpec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// Every nudge ends with the envelope instructions for its kind's payload, with no template marker left.
class NudgeTest {
    @ParameterizedTest
    @ValueSource(strings = {"review", "impl", "plan", "chore"})
    void everyNudgeAsksForTheEnvelope(String name, @TempDir Path run) throws Exception {
        var kindName = Kind.Name.of(name).orElseThrow();
        Kind kind = kindName == Kind.Name.CHORE ? new Kind.Chore()
                : Kind.agent(kindName, new Omp(), Ide.OFF, Optional.of(new PlanSpec(Path.of("/p/PLAN.md"))), Kind.Access.EDIT);
        Runner.writeRunConfig(run, Path.of("/repo"), kind, true);
        var nudge = Files.readString(run.resolve("nudge.md"));
        assertFalse(nudge.contains("{{"), nudge);
        assertTrue(nudge.contains("`status` is one of:"), nudge);
        var verdictKind = kind.expect() == xr.envelope.Envelope.Expect.VERDICT;
        assertEquals(verdictKind, nudge.contains("`verdict` holds the verdict"), nudge);
        assertEquals(!verdictKind, nudge.contains("report.files_modified"), nudge);
    }

    @Test
    void agyImplUsesTheImplementationEnvelopeNudge(@TempDir Path run) throws Exception {
        var kind = new Kind.Impl(new Agy(), Ide.AUTO);
        Runner.writeRunConfig(run, Path.of("/repo"), kind, false);
        var nudge = Files.readString(run.resolve("nudge.md"));
        assertFalse(nudge.contains("{{"), nudge);
        assertTrue(nudge.contains("Never commit"), nudge);
        assertTrue(nudge.contains("report.files_modified"), nudge);
        assertTrue(nudge.contains("fenced json block"), nudge);
    }

    @Test
    void aFullAccessImplGetsItsOwnNudge(@TempDir Path run) throws Exception {
        assertEquals("nudge-impl.md", new Kind.Impl(new Omp(), Ide.OFF).nudge());
        var full = new Kind.Impl(new Omp(), Ide.OFF, Kind.Access.FULL);
        assertEquals("nudge-impl-full.md", full.nudge());
        Runner.writeRunConfig(run, Path.of("/repo"), full, false);
        var nudge = Files.readString(run.resolve("nudge.md"));
        assertFalse(nudge.contains("{{"), nudge);
        assertTrue(nudge.contains("report.files_modified"), nudge);
        assertTrue(nudge.contains("Commit on the current branch only when the brief asks for commits"), nudge);
        assertTrue(nudge.contains("merge another branch into the current branch only when the brief asks for that merge"), nudge);
        assertTrue(nudge.contains("Never push, create or switch branches, rebase, reset published history, stash, or open PRs or issues"), nudge);
        assertFalse(nudge.contains("Never commit"), nudge);
    }
}
