package xr.session;

import xr.harness.HarnessName;
import xr.ide.Ide;
import xr.json.Json;
import xr.model.Effort;
import xr.state.SessionId;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/// `runs/<id>/turn-<n>-spec.json`: everything `xr run-turn` needs to run a launched turn without a `start` event, written inside the launch transaction and referenced (with its sha-256) by the `launch` event. Once referenced it is never written again.
///
/// `kind` with `harness`, `plan`, `ide` and `access` (present for a full-access impl only) is the session kind as of this turn; `postBudget` is the post-processing budget (parsing and validation, plus a chore's acceptance timeout); `message` is the prompt file and `argv` the harness command; `planSha256` is the plan file's hash at launch, for the round's verdict.
public record TurnFile(Kind.Name kind, HarnessName harness, Optional<Path> plan, Optional<Ide> ide, Optional<Kind.Access> access, String model, Optional<Effort> thinking, Ide.Nav nav,
                       Path project, String title, Path runDir, List<Path> addDirs, Duration maxTime, Duration postBudget, Path message, List<String> argv,
                       Optional<String> planSha256, Optional<SessionId> harnessSession) {
    public TurnFile {
        addDirs = List.copyOf(addDirs);
        argv = List.copyOf(argv);
        if (argv.isEmpty()) throw new IllegalArgumentException("a turn spec with no command");
    }

    public String render() {
        var m = new LinkedHashMap<String, Object>();
        m.put("kind", kind.key());
        m.put("harness", harness.key());
        plan.ifPresent(p -> m.put("plan", p.toString()));
        ide.ifPresent(i -> m.put("ide", i.key()));
        access.ifPresent(a -> m.put("access", a.key()));
        m.put("model", model);
        thinking.ifPresent(t -> m.put("thinking", t.key()));
        m.put("nav", nav.name().toLowerCase(Locale.ROOT));
        m.put("project", project.toString());
        m.put("title", title);
        m.put("runDir", runDir.toString());
        m.put("addDirs", addDirs.stream().map(Path::toString).toList());
        m.put("maxTimeS", maxTime.toSeconds());
        m.put("postBudgetS", postBudget.toSeconds());
        m.put("message", message.toString());
        m.put("argv", argv);
        planSha256.ifPresent(s -> m.put("planSha256", s));
        harnessSession.ifPresent(s -> m.put("harnessSession", s.value()));
        return Json.write(m) + "\n";
    }

    public static TurnFile parse(String text) {
        var o = (Json.Obj) Json.parse(text.strip());
        var dirs = new ArrayList<Path>();
        ((Json.Arr) o.get("addDirs")).items().forEach(d -> dirs.add(Path.of(((Json.Str) d).value())));
        var argv = ((Json.Arr) o.get("argv")).items().stream().map(a -> ((Json.Str) a).value()).toList();
        return new TurnFile(Kind.Name.of(o.str("kind")).orElseThrow(), HarnessName.of(o.str("harness")).orElseThrow(),
                Optional.ofNullable(o.str("plan")).map(Path::of), Optional.ofNullable(o.str("ide")).map(Ide::parse), Optional.ofNullable(o.str("access")).map(Kind.Access::parse), o.str("model"),
                Optional.ofNullable(o.str("thinking")).map(Effort::parse), Ide.Nav.valueOf(o.str("nav").toUpperCase(Locale.ROOT)), Path.of(o.str("project")),
                o.str("title"), Path.of(o.str("runDir")), dirs, Duration.ofSeconds((long) o.num("maxTimeS")), Duration.ofSeconds((long) o.num("postBudgetS")),
                Path.of(o.str("message")), argv, Optional.ofNullable(o.str("planSha256")), Optional.ofNullable(o.str("harnessSession")).map(SessionId::new));
    }

    /// The spec of a turn about to launch.
    static TurnFile of(TurnSpec turn, Path message, List<String> argv, Duration postBudget, Optional<String> planSha256, Optional<SessionId> harnessSession) {
        var review = turn.review();
        var kind = review.kind();
        return new TurnFile(kind.name(), kind.harness().id(), kind instanceof Kind.Plan p ? Optional.of(p.spec().path()) : Optional.empty(),
                kind instanceof Kind.Agent a ? Optional.of(a.ide()) : Optional.empty(), kind.fullAccess() ? Optional.of(Kind.Access.FULL) : Optional.empty(), review.model(),
                turn instanceof TurnSpec.Agent a ? Optional.of(a.thinking()) : Optional.empty(), turn instanceof TurnSpec.Agent a ? a.nav() : Ide.Nav.NONE,
                review.project(), review.title(), review.runDir(), review.addDirs(), turn.maxTime(), postBudget, message, argv, planSha256, harnessSession);
    }

    /// The prompt and the limits of this turn as a [TurnSpec] of `review` (the session as the log has it), for the harness environment and post-processing.
    TurnSpec turnSpec(Review review, xr.state.TurnNo n, String messageText) {
        var r = review.withAddDirs(addDirs);
        return switch (r.kind()) {
            case Kind.Agent a -> new TurnSpec.Agent(r, a, n, messageText, thinking.orElseThrow(), maxTime, nav, harnessSession);
            case Kind.Chore c -> throw new xr.cli.UserError("chore sessions are retired; xr no longer runs chores");
        };
    }
}
