package xr.cli;

import xr.envelope.Envelope;
import xr.session.Kind;
import xr.session.Runner;

import java.io.IOException;
import java.util.List;

/// `xr template <name> [--kind review|plan|impl] [--title <t>]`: the brief templates, printed to fill in. `handoff` is a zero-context brief (task, context, relevant files, current state, what was tried, decisions, acceptance criteria, constraints); `advisor` is the analysis-only suffix for an opinion from another model family; `subagent` is a Claude Code subagent brief that ends with the envelope contract of its kind and the marker the xr-bridge mod looks for.
public final class Templates {
    private Templates() {}

    static final List<String> NAMES = List.of("handoff", "advisor", "subagent");

    /// The marker a subagent brief ends with; the xr-bridge mod validates and records the report of an Agent call whose prompt holds it.
    public static String marker(Kind.Name kind) {
        return "<xr-envelope-contract kind=\"" + kind.key() + "\"/>";
    }

    public static void print(Flags f) throws IOException {
        if (f.positional().size() != 1 || !NAMES.contains(f.positional().getFirst())) {
            throw new UserError("usage: xr template " + String.join("|", NAMES) + " [--kind review|plan|impl] [--title <t>]");
        }
        var name = f.positional().getFirst();
        if (!name.equals("subagent") && f.get("kind").isPresent()) throw new UserError("--kind goes with xr template subagent");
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
            text = text.replace("{{NUDGE}}", nudge.stripTrailing() + "\n").replace("<xr-envelope-contract kind=\"{{KIND}}\"/>", marker(kind));
        }
        System.out.print(text);
    }
}
