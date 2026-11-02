package xr.plan;

import xr.cli.Flags;
import xr.cli.UserError;

import java.nio.file.Files;
import java.nio.file.Path;

// ---------------------------------------------------------------- plan reviews

/// `xr plan` options: the plan file the reviewer reads (absolute). A plan review runs until the reviewer agrees or blocks; there is no round limit.
public record PlanSpec(Path path) {
    public static PlanSpec parse(Flags f) {
        var plan = Path.of(f.required("plan", "absolute path of the plan file to review")).toAbsolutePath().normalize();
        if (!Files.isRegularFile(plan)) throw new UserError("--plan must be an existing file: " + plan);
        return new PlanSpec(plan);
    }
}
