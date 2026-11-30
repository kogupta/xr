package xr.cli;

import xr.chore.Chore;
import xr.friction.FrictionLog;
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
///
/// A report with the `--agent` of an earlier recorded session of the same kind (the subagent continued through SendMessage) is that session's next turn, so its latest turn, and with it `xr list --attention`, is the subagent's latest report.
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
        var kind = Kind.agent(name, new CcSubagent(), Ide.OFF, plan, Kind.Access.EDIT);
        var title = f.get("title").orElse(Args.firstLine(report));
        var agent = f.get("agent").map(String::strip).filter(s -> !s.isEmpty());
        var planSha = plan.isPresent() ? Optional.of(Chore.sha256(Files.readAllBytes(plan.get().path()))) : Optional.<String>empty();
        var recorded = Reviews.LOG.transaction(tx -> {
            var earlier = agent.isPresent() ? continued(tx.history(), agent.get(), kind, model, project, Launcher.orchestrator()) : Optional.<Review>empty();
            if (earlier.isPresent()) xr.state.Ownership.require(tx.history(), earlier.get().id());
            var review = earlier.map(r -> r.withKind(kind)).orElse(null);
            var runDir = review == null ? Runner.newRunDir(Reviews.STATE) : review.runDir();
            var n = review == null ? TurnNo.FIRST : review.latest().n().next();
            var reportFile = Files.writeString(runDir.resolve("turn-" + n + "-report.md"), report);
            if (agent.isPresent() && review == null) Files.writeString(runDir.resolve("agent-id"), agent.get() + "\n");
            var spec = runDir.resolve("turn-" + n + "-spec.json");
            var specBytes = (Json.write(Map.of("recorded", UNIT, "report", reportFile.toString())) + "\n").getBytes(UTF_8);
            Files.write(spec, specBytes);
            if (review == null) {
                review = new Review(ReviewId.of(runDir.getFileName().toString()), kind, model, project, List.of(), title, runDir, Optional.empty(), new ArrayList<>());
            }
            var finish = PostProcess.finish(review, n, planSha, 0, false);
            var events = new ArrayList<Event>();
            events.add(new Event.Launch(review.id(), n, Instant.now(), UNIT, spec, Chore.sha256(specBytes), Optional.empty(), Optional.empty(),
                    new Event.TurnSettings.Agent(thinking, Ide.OFF), List.of(),
                    n.isFirst() ? Optional.of(new Event.Opening(kind, model, project, title, runDir)) : Optional.empty(), Launcher.orchestrator()));
            if (n.isFirst()) xr.state.Ownership.opening(review.id()).ifPresent(events::add);
            events.addAll(finish.events(review, n, false));
            tx.append(events);
            var rid = review.id();
            var fr = finish.friction(review, Optional.empty());
            if (fr.isPresent()) FrictionLog.of(Reviews.LOG).observed(tx.history(), rid, Optional.of(n), fr.get().kind(), fr.get().detail());
            return new Recorded(review.id(), n);
        });
        var h = Reviews.LOG.readQuietly();
        Invocations.target(recorded.id(), recorded.turn());
        var review = h.find(recorded.id());
        // this report's own turn, not whatever a concurrent record of the same agent appended after it
        var turn = review.turns().stream().filter(t -> t.n().equals(recorded.turn())).findFirst().orElseThrow();
        IO.println(Outcomes.describe(h, review, turn, false, Waiter.STALL));
        return Outcomes.exitCode(h, review, turn, false);
    }

    /// The session and turn one `xr record` appended.
    record Recorded(ReviewId id, TurnNo turn) {}

    /// The latest recorded session whose subagent had this agent id, for the same orchestrator, kind, model, project and plan file: a report the subagent gave after a SendMessage continuation is that session's next turn, so it supersedes the earlier turn's attention. A report that differs in any of these is a session of its own, so evidence checks and calibration never read another report's metadata.
    static Optional<Review> continued(xr.state.History h, String agent, Kind kind, String model, java.nio.file.Path project, Optional<String> orchestrator) throws IOException {
        Review found = null;
        for (var r : h.reviews().values()) {
            if (r.harness().id() != HarnessName.CC_SUBAGENT || r.kind().name() != kind.name() || !r.model().equals(model) || !r.project().equals(project)) continue;
            var owner = xr.state.Ownership.current(h, r.id());
            var requested = Optional.ofNullable(System.getenv("XR_OWNER")).filter(s -> !s.isBlank());
            if (!owner.map(Event.Ownership::owner).equals(requested)) continue;
            if (!planPath(r.kind()).equals(planPath(kind))) continue;
            var opened = h.events().stream().filter(e -> e instanceof Event.Launch l && l.id().equals(r.id()) && l.turn().isFirst()).map(Event.Launch.class::cast).findFirst();
            if (opened.isEmpty() || !opened.get().orchestrator().equals(orchestrator)) continue;
            var file = r.runDir().resolve("agent-id");
            if (Files.exists(file) && Files.readString(file).strip().equals(agent)) found = r;
        }
        return Optional.ofNullable(found);
    }

    private static Optional<java.nio.file.Path> planPath(Kind kind) {
        return kind instanceof Kind.Plan p ? Optional.of(p.spec().path()) : Optional.empty();
    }
}
