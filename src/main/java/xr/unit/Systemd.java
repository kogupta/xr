package xr.unit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/// The real user manager: `systemd-run --user` and `systemctl --user`.
public final class Systemd implements Units {
    /// Long enough for a stop job (systemd's default stop timeout is 90 s).
    static final long TIMEOUT_S = 180;

    public Outcome run(List<String> args) throws IOException, InterruptedException {
        var cmd = new ArrayList<>(List.of("systemd-run"));
        cmd.addAll(args);
        return exec(cmd);
    }

    public Map<String, Status> show(Collection<String> units) throws IOException, InterruptedException {
        if (units.isEmpty()) return Map.of();
        var cmd = new ArrayList<>(List.of("systemctl", "--user", "show", "-p", String.join(",", PROPERTIES)));
        cmd.addAll(units);
        var outcome = exec(cmd);
        if (!outcome.ok()) throw new IOException("systemctl --user show failed (exit " + outcome.exit() + "): " + outcome.output().strip());
        var parsed = new java.util.LinkedHashMap<>(Units.parseShow(outcome.output()));
        for (var u : units) parsed.putIfAbsent(u, Status.notFound(u));
        return parsed;
    }

    public Outcome stop(String unit) throws IOException, InterruptedException {
        return exec(List.of("systemctl", "--user", "stop", unit));
    }

    public void resetFailed(String unit) throws IOException, InterruptedException {
        exec(List.of("systemctl", "--user", "reset-failed", unit));
    }

    public java.util.Optional<Activation> activation(String unit) throws IOException, InterruptedException {
        var outcome = exec(List.of("systemctl", "--user", "show", "--timestamp=unix", "-p", "ActiveEnterTimestamp,ActiveEnterTimestampMonotonic", unit));
        return outcome.ok() ? Units.parseActivation(outcome.output()) : java.util.Optional.empty();
    }

    static Outcome exec(List<String> cmd) throws IOException, InterruptedException {
        var out = Files.createTempFile("xr-systemd", ".out");
        try {
            var p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(out.toFile())
                    .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile())).start();
            if (!p.waitFor(TIMEOUT_S, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new Outcome(124, "`" + String.join(" ", cmd) + "` did not finish within " + TIMEOUT_S + "s");
            }
            return new Outcome(p.exitValue(), Files.readString(out));
        } finally {
            Files.deleteIfExists(out);
        }
    }
}
