package xr.cli;

import xr.envelope.Envelope;
import xr.session.Kind;
import xr.session.Runner;

import java.io.IOException;
import java.util.List;

/// `xr template handoff|advisor [--title <t>] | xr template subagent --kind review|plan|impl [--plan <abs file>] [--title <t>]`: the brief templates, printed to fill in. `handoff` is a zero-context brief (task, context, relevant files, current state, what was tried, decisions, acceptance criteria, constraints); `advisor` is the analysis-only suffix for an opinion from another model family; `subagent` is a Claude Code subagent brief that ends with the envelope contract of its kind and the marker the xr-bridge mod looks for (with `plan="<file>"` for a plan review, from `--plan`).
public final class Templates {
    private Templates() {}

    static final List<String> NAMES = List.of("handoff", "advisor", "subagent");

    /// The marker a subagent brief ends with; the xr-bridge mod validates and records the report of an Agent call whose prompt holds it. A plan review names its plan file, which `xr record --plan` needs.
    public static String marker(Kind.Name kind, java.util.Optional<java.nio.file.Path> plan) {
        return "<xr-envelope-contract kind=\"" + kind.key() + "\"" + plan.map(p -> " plan=\"" + Turns.xml(p.toString()) + "\"").orElse("") + "/>";
    }

    private static final List<String> KINDS = List.of("review", "plan", "impl");

    public static final String USAGE = "usage: xr template handoff|advisor [--title <t>] | xr template subagent --kind review|plan|impl [--plan <abs file>] [--title <t>]";

    /// A session kind asked for as if it were a template name: say which command gives the brief.
    private static UserError kindIsNotATemplate(String kind) {
        var subagent = "xr template subagent --kind " + kind + (kind.equals("plan") ? " --plan <abs file>" : "");
        return new UserError(kind + " is a --kind, not a template: " + subagent + " for a Claude Code subagent brief, xr template handoff for a brief to xr start or xr impl");
    }

    public static void print(Flags f) throws IOException {
        var asked = f.positional().isEmpty() ? f.get("kind").or(() -> f.get("plan").map(p -> "plan")) : f.positional().stream().findFirst();
        if (asked.filter(KINDS::contains).isPresent()) throw kindIsNotATemplate(asked.get());
        if (f.positional().size() != 1 || !NAMES.contains(f.positional().getFirst())) throw new UserError(USAGE);
        var name = f.positional().getFirst();
        if (!name.equals("subagent") && (f.get("kind").isPresent() || f.get("plan").isPresent())) throw new UserError("--kind and --plan go with xr template subagent");
        var text = Env.resource("templates/" + name + ".md").replace("{{TITLE}}", f.get("title").orElse("<the task in one line>"));
        if (name.equals("subagent")) {
            var key = f.required("kind", "review, plan or impl: what the subagent's envelope carries");
            var kind = Kind.Name.of(key).filter(k -> k != Kind.Name.CHORE).orElseThrow(() -> new UserError("--kind takes review, plan or impl; got: " + key));
            var nudge = switch (kind) {
                case REVIEW -> Runner.nudge("nudge.md", Envelope.Expect.VERDICT, false, "the project");
                case PLAN -> Runner.nudge("nudge-plan.md", Envelope.Expect.VERDICT, false, "the project");
                case IMPL -> Runner.nudge("nudge-impl.md", Envelope.Expect.REPORT, false, "the project");
                case CHORE -> throw new IllegalStateException();
            };
            if (kind != Kind.Name.PLAN && f.get("plan").isPresent()) throw new UserError("--plan goes with --kind plan");
            var plan = kind == Kind.Name.PLAN ? java.util.Optional.of(xr.plan.PlanSpec.parse(f).path()) : java.util.Optional.<java.nio.file.Path>empty();
            text = text.replace("{{NUDGE}}", nudge.stripTrailing() + "\n").replace("<xr-envelope-contract kind=\"{{KIND}}\"/>", marker(kind, plan));
        }
        System.out.print(text);
    }
}
