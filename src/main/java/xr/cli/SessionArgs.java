package xr.cli;

import xr.harness.Agy;
import xr.harness.ChoreHarness;
import xr.ide.Ide;
import xr.model.Effort;
import xr.model.ModelArg;
import xr.plan.PlanSpec;
import xr.plan.PlanCheck;
import xr.session.Kind;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/// The flags of the launching commands, each parsed once into typed values. A combination xr cannot run is a [UserError] here, before any model starts: an IDE mode the harness refuses ([Kind.Agent]), `--thinking` or `--ide` on a chore ([Ask#forKind]).
public final class SessionArgs {
    private SessionArgs() {}

    /// `xr start`, `xr impl` and `xr plan`: the session kind (harness, ide mode, impl access and plan file), the model id, the thinking level, the project and the limits.
    public record Start(Kind.Agent kind, String model, Effort thinking, Path project, List<Path> addDirs, Duration maxTime, Optional<String> title, String brief) {
        public Start {
            addDirs = List.copyOf(addDirs);
        }

        public static Start parse(Flags f, Kind.Name name) {
            var asked = ModelArg.forSession(f.required("model", "pick one from `xr models`"));
            if (asked.harness() instanceof Agy && name != Kind.Name.IMPL) throw new UserError("agy runs implementation sessions and chores");
            var thinking = Effort.parse(f.required("thinking", "pick a level listed for the model in `xr models`"));
            var project = Args.projectDir(f, "absolute path of the repo to work in");
            if (f.positional().size() != 1) {
                throw new UserError("start takes exactly one brief file (or - for stdin)");
            }
            var mode = Commands.requestedIde(f, Ide.AUTO);
            var plan = name == Kind.Name.PLAN ? Optional.of(PlanSpec.parse(f)) : Optional.<PlanSpec>empty();
            plan.ifPresent(p -> PlanCheck.requireValid(p.path()));
            var access = f.get("access").map(Kind.Access::parse).orElse(Kind.Access.EDIT);
            var kind = Kind.agent(name, asked.harness(), mode, plan, access);
            var addDirs = new ArrayList<>(f.get("add-dir").map(Args::addDirs).orElse(List.of()));
            // the reviewer must read the plan file, which often lives outside the project
            if (kind instanceof Kind.Plan p && !p.spec().path().startsWith(project) && !addDirs.contains(p.spec().path().getParent())) {
                addDirs.add(p.spec().path().getParent());
            }
            var maxTime = f.get("max-time").map(Args::maxTime).orElse(kind.defaultMaxTime());
            return new Start(kind, asked.model(), thinking, project, addDirs, maxTime, f.get("title"), f.positional().getFirst());
        }
    }

    /// `xr chore`: an agy model, a git project and a time limit; no thinking level and no ide mode.
    public record Chore(ChoreHarness harness, String model, Path project, Duration maxTime, Optional<String> title, String brief) {
        /// The agy model for chores unless `--model` says otherwise (owner's choice, 2026-10-02).
        static final String DEFAULT_MODEL = "gemini-3.8-flash-medium";

        public static Chore parse(Flags f) {
            var chosen = f.get("model").map(ModelArg::forChore).orElse(new ModelArg.ForChore(new Agy(), DEFAULT_MODEL));
            var project = Args.projectDir(f, "absolute path of the git repo to work in");
            if (f.positional().size() != 1) {
                throw new UserError("chore takes exactly one brief file (or - for stdin)");
            }
            var maxTime = f.get("max-time").map(Args::maxTime).orElse(new Kind.Chore().defaultMaxTime());
            return new Chore(chosen.harness(), chosen.model(), project, maxTime, f.get("title"), f.positional().getFirst());
        }
    }

    /// `xr ask`: the session (default the last one), the message and the per-turn overrides.
    public record Ask(Optional<String> id, String message, Optional<Effort> thinking, Optional<Ide> ide, List<Path> addDirs, Optional<Duration> maxTime) {
        public Ask {
            addDirs = List.copyOf(addDirs);
        }

        public static Ask parse(Flags f) {
            var pos = f.positional();
            if (pos.isEmpty() || pos.size() > 2) {
                throw new UserError("ask takes [<review-id>] <message | @file>");
            }
            return new Ask(pos.size() == 2 ? Optional.of(pos.getFirst()) : Optional.empty(), pos.getLast(),
                    f.get("thinking").map(Effort::parse), f.get("ide").map(Ide::parse), f.get("add-dir").map(Args::addDirs).orElse(List.of()),
                    f.get("max-time").map(Args::maxTime));
        }

        /// What this ask may change for a session of `kind`: a chore takes neither `--thinking` nor `--ide`.
        public Turn forKind(Kind kind) {
            return switch (kind) {
                case Kind.Chore c -> {
                    if (thinking.isPresent()) {
                        throw new UserError("a chore has no --thinking: the agy model id carries its effort; start a new chore with another --model");
                    }
                    if (ide.isPresent()) throw new UserError("a chore has no --ide: it runs in agy without IDE tools");
                    yield new Turn.Chore();
                }
                case Kind.Agent a -> {
                    if (a instanceof Kind.Plan p) PlanCheck.requireValid(p.spec().path());
                    ide.ifPresent(Commands::warnIfNoIde);
                    yield new Turn.Agent(a.withIde(ide.orElse(a.ide())), thinking);
                }
            };
        }

        /// The turn settings an ask resolves to.
        public sealed interface Turn {
            record Chore() implements Turn {}

            /// `kind` carries the ide mode for this and later turns; an absent `thinking` keeps the last turn's.
            record Agent(Kind.Agent kind, Optional<Effort> thinking) implements Turn {}
        }
    }
}
