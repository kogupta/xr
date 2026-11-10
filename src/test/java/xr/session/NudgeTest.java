package xr.session;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
                : Kind.agent(kindName, new Omp(), Ide.OFF, Optional.of(new PlanSpec(Path.of("/p/PLAN.md"))));
        Runner.writeRunConfig(run, Path.of("/repo"), kind, true);
        var nudge = Files.readString(run.resolve("nudge.md"));
        assertFalse(nudge.contains("{{"), nudge);
        assertTrue(nudge.contains("`status` is one of:"), nudge);
        var verdictKind = kind.expect() == xr.envelope.Envelope.Expect.VERDICT;
        assertEquals(verdictKind, nudge.contains("`verdict` holds the verdict"), nudge);
        assertEquals(!verdictKind, nudge.contains("report.files_modified"), nudge);
    }
}
