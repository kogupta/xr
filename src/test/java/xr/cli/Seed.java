package xr.cli;

import xr.chore.Chore;
import xr.harness.CcSubagent;
import xr.ide.Ide;
import xr.model.Effort;
import xr.session.Kind;
import xr.session.Runner;
import xr.state.Event;
import xr.state.ReviewId;
import xr.state.StateLog;
import xr.state.TurnNo;
import xr.state.TurnStatus;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/// A session for CLI tests that need one without running a harness: one ended cc-subagent review turn appended straight to the state log, owned by `owner` (generation 1) when given.
final class Seed {
    private Seed() {}

    static String session(XrProcess xr, Path project, Optional<String> owner, String lineage) throws Exception {
        var state = Files.createDirectories(xr.state());
        var runDir = Runner.newRunDir(state);
        var id = ReviewId.of(runDir.getFileName().toString());
        var spec = Files.writeString(runDir.resolve("turn-1-spec.json"), "{}\n");
        var kind = Kind.agent(Kind.Name.REVIEW, new CcSubagent(), Ide.OFF, Optional.empty(), Kind.Access.EDIT);
        var events = new ArrayList<Event>();
        events.add(new Event.Launch(id, TurnNo.FIRST, Instant.now(), "cc-subagent", spec, Chore.sha256(Files.readAllBytes(spec)), Optional.empty(), Optional.empty(),
                new Event.TurnSettings.Agent(Effort.parse("high"), Ide.OFF), List.of(),
                Optional.of(new Event.Opening(kind, "claude-opus-5-5", project, "t", runDir)), Optional.empty()));
        owner.ifPresent(o -> events.add(new Event.Ownership(id, "open", o, 1, lineage, "", "", "", 0)));
        events.add(new Event.End(id, TurnNo.FIRST, Instant.now(), 0, Optional.empty(), Optional.of(TurnStatus.DONE), Optional.empty(), false));
        StateLog.in(state).transaction(tx -> {
            tx.append(events);
            return null;
        });
        return id.value();
    }
}
