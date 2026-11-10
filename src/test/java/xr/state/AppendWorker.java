package xr.state;

import xr.harness.HarnessName;
import xr.plan.FindingId;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/// A separate JVM for [StateLogTest]: appends `<count>` label events for session `<id>` to the log in `<state dir>`, each through its own transaction.
public final class AppendWorker {
    public static void main(String[] args) throws Exception {
        var log = StateLog.in(Path.of(args[0]));
        var id = new ReviewId(args[1]);
        var count = Integer.parseInt(args[2]);
        var source = new AgentRef(HarnessName.CLAUDE, "opus");
        for (int i = 0; i < count; i++) {
            var item = new Event.LabelItem(new FindingId("F" + i), Event.Judgement.ACCEPT, Event.Basis.VERIFIED);
            log.transaction(tx -> {
                tx.append(new Event.Label(id, Instant.now(), source, List.of(item)));
                return null;
            });
        }
    }
}
