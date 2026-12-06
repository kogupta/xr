package xr.plan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import xr.cli.UserError;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DispositionsTest {
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "defer | follow up separately | DEFER",
            "reject | outside the requested scope | REJECT",
            "fix | protects C3 | FIX",
            "fix | protects the Goal | FIX",
            "accepted | addressed | ACCEPTED",
            "rejected | already covered | REJECTED",
            "superseded | replaced by F2 | SUPERSEDED",
    })
    void acceptsDispositions(String verb, String reason, Disposition.Resolution resolution) {
        var id = new FindingId("F1");
        assertEquals(List.of(new Disposition(id, resolution, reason)),
                PlanRounds.dispositions("## Dispositions\nF1: " + verb + " - " + reason + "\n", List.of(id)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"cleanup", "protects Goalkeeper", "protects XC3", "protects C3extra"})
    void fixRequiresACheckOrGoal(String reason) {
        var line = "F1: fix - " + reason;
        var error = assertThrows(UserError.class, () -> PlanRounds.dispositions("## Dispositions\n" + line + "\n", List.of(new FindingId("F1"))));
        assertEquals("a fix disposition names the check (C<n>) or the Goal it protects; got: " + line, error.getMessage());
    }

    @Test
    void unknownResolutionListsAllSixVerbs() {
        var error = assertThrows(UserError.class, () -> PlanRounds.dispositions("## Dispositions\nF1: maybe - reason\n", List.of(new FindingId("F1"))));
        assertEquals("unknown resolution 'maybe' for F1; valid: accepted, rejected, superseded, fix, defer, reject", error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"F1: fix", "F1: fix -", "F1: fix -   "})
    void emptyFixReasonKeepsTheMissingReasonError(String line) {
        var error = assertThrows(UserError.class, () -> PlanRounds.dispositions("## Dispositions\n" + line + "\n", List.of(new FindingId("F1"))));
        assertEquals("F1 has no reason after 'fix -'", error.getMessage());
    }

    @Test
    void malformedLineKeepsItsMessage() {
        var error = assertThrows(UserError.class, () -> PlanRounds.dispositions("## Dispositions\njust prose\n", List.of(new FindingId("F1"))));
        assertEquals("a disposition line reads `<id>: accepted|rejected|superseded - <reason>`; got: just prose", error.getMessage());
    }
}
