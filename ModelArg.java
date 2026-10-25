package xr;

import java.util.List;
import java.util.Optional;

/// `--model` as typed: `<harness>:<model>` names the harness, a bare id (`provider/id`) names none.
record ModelArg(Optional<String> harness, String model) {
    static ModelArg parse(String arg) {
        var colon = arg.indexOf(':');
        var slash = arg.indexOf('/');
        if (colon < 0 || (slash >= 0 && slash < colon)) return new ModelArg(Optional.empty(), arg);
        var harness = arg.substring(0, colon);
        if (!List.of("omp", "agy", "codex", "claude").contains(harness)) {
            throw new UserError("unknown harness '" + harness + "'; valid: omp, agy, codex, claude");
        }
        return new ModelArg(Optional.of(harness), arg.substring(colon + 1));
    }

    /// The model id without its prefix; a prefix must name the harness that this command runs.
    String forHarness(String want) {
        if (harness.isPresent() && !harness.get().equals(want)) {
            throw new UserError("--model " + harness.get() + ":" + model + " does not match this command; it takes " + want + ": or a bare id");
        }
        return model;
    }
}
