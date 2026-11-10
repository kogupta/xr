package xr.harness;

import xr.session.TurnSpec;

import java.io.IOException;
import java.util.List;

/// A harness that runs chores: agy, or the test harness ([Fake]).
public sealed interface ChoreHarness extends Harness permits Agy, Fake {
    /// argv for one chore turn
    List<String> command(TurnSpec.Chore turn) throws IOException;
}
