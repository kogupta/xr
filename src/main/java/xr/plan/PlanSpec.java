package xr.plan;

import xr.cli.Flags;
import xr.cli.UserError;

import java.nio.file.Files;
import java.nio.file.Path;

// ---------------------------------------------------------------- plan reviews

/// `xr plan` options: the plan file the reviewer reads (absolute), whether a REVISE starts another round, and the round limit.
public record PlanSpec(Path path, boolean loop, int maxRounds) {
    public static PlanSpec parse(Flags f) {
        var plan = Path.of(f.required("plan", "absolute path of the plan file to review")).toAbsolutePath().normalize();
        if (!Files.isRegularFile(plan)) throw new UserError("--plan must be an existing file: " + plan);
        var rounds = f.get("max-rounds").map(PlanSpec::rounds).orElse(5);
        return new PlanSpec(plan, f.get("no-loop").isEmpty(), rounds);
    }

    static int rounds(String value) {
        int n;
        try {
            n = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new UserError("--max-rounds must be an integer: " + value);
        }
        if (n < 1) throw new UserError("--max-rounds must be at least 1: " + value);
        return n;
    }
}
