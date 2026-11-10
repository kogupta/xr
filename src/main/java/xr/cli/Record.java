package xr.cli;

import xr.chore.Chore;
import xr.harness.CcSubagent;
import xr.harness.HarnessName;
import xr.ide.Ide;
import xr.json.Json;
import xr.model.Effort;
import xr.plan.PlanSpec;
import xr.session.Kind;
import xr.session.Launcher;
import xr.session.Outcomes;
import xr.session.PostProcess;
import xr.session.Review;
import xr.session.Reviews;
import xr.session.Runner;
import xr.session.Waiter;
import xr.state.Event;
import xr.state.ReviewId;
import xr.state.TurnNo;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static java.nio.charset.StandardCharsets.UTF_8;

/// `xr record --harness cc-subagent --model <id> --thinking <level> --kind review|plan|impl --project <abs dir> [--title <t>] [--plan <abs file>] [--agent <agent id>] <report | ->`: a Claude Code subagent's final report as a session of one ended turn.
///
/// The report is read with the envelope rules of its kind, as a supervisor reads a turn's final answer ([PostProcess]): the session gets a `launch` (unit `cc-subagent`, never started), the verdict of a plan or review, and the `end` with the envelope's status, in one decision. So `xr list`, `result`, `status`, `calib` and `label` cover subagents like any other reviewer. xr never runs a turn of such a session.
public final class Record {
    private Record() {}

    /// The name a recorded turn's launch gives as its unit: no unit ever runs.
    static final String UNIT = "cc-subagent";

    public static int record(Flags f) throws IOException, InterruptedException {
        var harness = HarnessName.parse(f.required("harness", "cc-subagent"));
        if (harness != HarnessName.CC_SUBAGENT) throw new UserError("xr record takes --harness cc-subagent; xr runs " + harness.key() + " turns itself");
        var model = f.required("model", "the model the subagent ran, e.g. claude-opus-5-5");
        var thinking = Effort.parse(f.required("thinking", "the effort the subagent ran at"));
        var kindKey = f.required("kind", "review, plan or impl");
        var name = Kind.Name.of(kindKey).filter(n -> n != Kind.Name.CHORE)
                .orElseThrow(() -> new UserError("--kind takes review, plan or impl; got: " + kindKey));
        var project = Args.projectDir(f, "absolute path of the project the subagent worked in");
        if (f.positional().size() != 1) throw new UserError("record takes one report file (or - for stdin)");
        if (name != Kind.Name.PLAN && f.get("plan").isPresent()) throw new UserError("--plan goes with --kind plan");
        var plan = name == Kind.Name.PLAN ? Optional.of(PlanSpec.parse(f)) : Optional.<PlanSpec>empty();
        var report = Args.readArg(f.positional().getFirst(), true);
        var kind = Kind.agent(name, new CcSubagent(), Ide.OFF, plan);
        var title = f.get("title").orElse(Args.firstLine(report));
        var agent = f.get("agent").map(String::strip).filter(s -> !s.isEmpty());
        var planSha = plan.isPresent() ? Optional.of(Chore.sha256(Files.readAllBytes(plan.get().path()))) : Optional.<String>empty();
        var id = Reviews.LOG.transaction(tx -> {
            var runDir = Runner.newRunDir(Reviews.STATE);
            var reportFile = Files.writeString(runDir.resolve("turn-1-report.md"), report);
            if (agent.isPresent()) Files.writeString(runDir.resolve("agent-id"), agent.get() + "\n");
            var spec = runDir.resolve("turn-1-spec.json");
            var specBytes = (Json.write(Map.of("recorded", UNIT, "report", reportFile.toString())) + "\n").getBytes(UTF_8);
            Files.write(spec, specBytes);
            var review = new Review(ReviewId.of(runDir.getFileName().toString()), kind, model, project, List.of(), title, runDir, Optional.empty(), new ArrayList<>());
            var finish = PostProcess.finish(review, TurnNo.FIRST, planSha, 0, false);
            var events = new ArrayList<Event>();
            events.add(new Event.Launch(review.id(), TurnNo.FIRST, Instant.now(), UNIT, spec, Chore.sha256(specBytes), Optional.empty(), Optional.empty(),
                    new Event.TurnSettings.Agent(thinking, Ide.OFF), List.of(), Optional.of(new Event.Opening(kind, model, project, title, runDir)),
                    Launcher.orchestrator()));
            events.addAll(finish.events(review, TurnNo.FIRST, false));
            tx.append(events);
            return review.id();
        });
        var h = Reviews.LOG.readQuietly();
        var review = h.find(id);
        var turn = review.latest();
        IO.println(Outcomes.describe(h, review, turn, false, Waiter.STALL));
        return Outcomes.exitCode(h, review, turn, false);
    }
}
