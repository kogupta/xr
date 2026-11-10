package xr.unit;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/// A user manager in memory for in-process tests: `run` makes a unit active (or fails with [#runExit]), `stop` removes it (or fails with [#stopFails]), and [#gone] makes one disappear as a dead supervisor's would.
public final class FakeUnits implements Units {
    public final Map<String, Status> units = new ConcurrentHashMap<>();
    public final List<List<String>> runs = Collections.synchronizedList(new ArrayList<>());
    public volatile int runExit = 0;
    public volatile boolean stopFails = false;

    public Outcome run(List<String> args) {
        runs.add(List.copyOf(args));
        var unit = args.stream().filter(a -> a.startsWith("--unit=")).findFirst().orElseThrow().substring("--unit=".length());
        if (runExit == 0) units.put(unit, new Status(unit, "loaded", "active", "running", "success", 0, 0, 1, "inv-" + unit));
        return new Outcome(runExit, runExit == 0 ? "" : "Failed to start transient service unit");
    }

    public Map<String, Status> show(Collection<String> names) {
        var out = new LinkedHashMap<String, Status>();
        for (var n : names) out.put(n, units.getOrDefault(n, Status.notFound(n)));
        return out;
    }

    public Outcome stop(String unit) {
        if (stopFails) return new Outcome(1, "Job for " + unit + " canceled.");
        units.remove(unit);
        return new Outcome(0, "");
    }

    public void resetFailed(String unit) {
    }

    /// The activations [#activation] reports; a unit missing here reports none.
    public final Map<String, Activation> activations = new ConcurrentHashMap<>();

    public java.util.Optional<Activation> activation(String unit) {
        return java.util.Optional.ofNullable(activations.get(unit));
    }

    /// The unit stops with no end: its supervisor died.
    public void gone(String unit) {
        units.remove(unit);
    }
}
