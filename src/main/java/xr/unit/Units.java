package xr.unit;

import java.io.IOException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// The systemd user manager as xr uses it: start a transient unit, ask about units, stop one, and reset a failed one. [Systemd] runs the real commands; tests substitute their own.
public interface Units {
    /// What `systemctl --user show` reports about one unit. A unit that never existed or was unloaded (a unit that exited 0 is unloaded at once) reports `LoadState=not-found` and `ActiveState=inactive`.
    record Status(String unit, String loadState, String activeState, String subState, String result, int execMainCode, int execMainStatus, long execMainPid,
                  String invocationId) {
        static final Set<String> ALIVE = Set.of("active", "activating", "deactivating", "reloading");

        /// The unit still runs (or is starting or stopping): its turn is not lost.
        public boolean alive() {
            return ALIVE.contains(activeState);
        }

        /// A failed unit stays loaded with its result until `reset-failed`.
        public boolean failed() {
            return activeState.equals("failed");
        }

        public static Status notFound(String unit) {
            return new Status(unit, "not-found", "inactive", "dead", "success", 0, 0, 0, "");
        }
    }

    /// A command's exit code and its output (stdout and stderr together).
    record Outcome(int exit, String output) {
        public boolean ok() {
            return exit == 0;
        }
    }

    /// `systemd-run` with these arguments (after `systemd-run`).
    Outcome run(List<String> args) throws IOException, InterruptedException;

    /// One `systemctl --user show` call for all of `units`; a unit missing from the answer is not found.
    Map<String, Status> show(Collection<String> units) throws IOException, InterruptedException;

    /// `systemctl --user stop`, which returns once the stop job has finished.
    Outcome stop(String unit) throws IOException, InterruptedException;

    /// `systemctl --user reset-failed`, so a failed unit does not stay loaded once its turn is recorded.
    void resetFailed(String unit) throws IOException, InterruptedException;

    /// When a unit became active, on the wall clock (`ActiveEnterTimestamp`, whole seconds) and on CLOCK_MONOTONIC (`ActiveEnterTimestampMonotonic`, microseconds), which does not count time the host is suspended.
    record Activation(java.time.Instant wall, long monoMicros) {}

    /// The unit's [Activation]; empty when the unit is not loaded or never became active.
    java.util.Optional<Activation> activation(String unit) throws IOException, InterruptedException;

    /// The output of `systemctl show --timestamp=unix -p ActiveEnterTimestamp,ActiveEnterTimestampMonotonic <unit>`: `ActiveEnterTimestamp=@<seconds>` (empty when never active) and `ActiveEnterTimestampMonotonic=<microseconds>` (0 when never active).
    static java.util.Optional<Activation> parseActivation(String output) {
        var props = new LinkedHashMap<String, String>();
        for (var line : output.lines().toList()) {
            var eq = line.indexOf('=');
            if (eq > 0) props.put(line.substring(0, eq), line.substring(eq + 1).strip());
        }
        var wall = props.getOrDefault("ActiveEnterTimestamp", "");
        var mono = longNum(props.get("ActiveEnterTimestampMonotonic"));
        if (!wall.startsWith("@") || mono <= 0) return java.util.Optional.empty();
        var seconds = longNum(wall.substring(1));
        return seconds <= 0 ? java.util.Optional.empty() : java.util.Optional.of(new Activation(java.time.Instant.ofEpochSecond(seconds), mono));
    }

    /// The properties [#show] asks for; `Id` pairs each block of the answer with its unit.
    List<String> PROPERTIES = List.of("Id", "LoadState", "ActiveState", "SubState", "Result", "ExecMainCode", "ExecMainStatus", "ExecMainPID", "InvocationID");

    /// The output of `systemctl show -p <PROPERTIES> <unit>...`: one block of `Key=value` lines per unit, blocks separated by a blank line.
    static Map<String, Status> parseShow(String output) {
        var out = new LinkedHashMap<String, Status>();
        for (var block : output.split("\n\\s*\n")) {
            var props = new LinkedHashMap<String, String>();
            for (var line : block.lines().toList()) {
                var eq = line.indexOf('=');
                if (eq > 0) props.put(line.substring(0, eq), line.substring(eq + 1));
            }
            var id = props.get("Id");
            if (id == null || id.isEmpty()) continue;
            out.put(id, new Status(id, props.getOrDefault("LoadState", "not-found"), props.getOrDefault("ActiveState", "inactive"),
                    props.getOrDefault("SubState", ""), props.getOrDefault("Result", ""), integer(props.get("ExecMainCode")),
                    integer(props.get("ExecMainStatus")), longNum(props.get("ExecMainPID")), props.getOrDefault("InvocationID", "")));
        }
        return out;
    }

    private static int integer(String s) {
        try {
            return s == null ? 0 : Integer.parseInt(s.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static long longNum(String s) {
        try {
            return s == null ? 0 : Long.parseLong(s.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
