package xr.cli;

import java.io.IOException;
import java.util.List;

/// `xr template handoff|advisor [--title <t>]`: the brief templates, printed to fill in. `handoff` is a zero-context brief (task, context, relevant files, current state, what was tried, decisions, acceptance criteria, constraints); `advisor` is the analysis-only suffix for an opinion from another model family.
public final class Templates {
    private Templates() {}

    static final List<String> NAMES = List.of("handoff", "advisor");

    public static final String USAGE = "usage: xr template handoff|advisor [--title <t>]";

    public static void print(Flags f) throws IOException {
        if (f.positional().size() != 1 || !NAMES.contains(f.positional().getFirst())) throw new UserError(USAGE);
        var name = f.positional().getFirst();
        System.out.print(Env.resource("templates/" + name + ".md").replace("{{TITLE}}", f.get("title").orElse("<the task in one line>")));
    }
}
