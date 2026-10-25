package xr;

import static xr.Xr.*;

import java.util.List;

/// A review or an implementation session (`kind`): one harness session, many turns.
record Review(String id, String kind, String harnessName, String model, String thinking, String project, String addDirs, Ide ide,
              String title, String runDir, String session, List<Turn> turns, PlanSpec plan) {
    Review(String id, String kind, String harnessName, String model, String thinking, String project, String addDirs, Ide ide,
           String title, String runDir, String session, List<Turn> turns) {
        this(id, kind, harnessName, model, thinking, project, addDirs, ide, title, runDir, session, turns, null);
    }

    boolean running() {
        return !turns.isEmpty() && turns.getLast().state().equals("running");
    }

    String defaultMaxTime() {
        return switch (kind) {
            case "impl" -> DEFAULT_IMPL_MAX_TIME;
            case "chore" -> DEFAULT_CHORE_MAX_TIME;
            default -> DEFAULT_MAX_TIME;
        };
    }

    /// The CLI that runs this session, as named in state.
    Harness harness() {
        return Harness.named(harnessName);
    }

    Review withAddDirs(String dirs) {
        return new Review(id, kind, harnessName, model, thinking, project, dirs, ide, title, runDir, session, turns, plan);
    }

    Review withIde(Ide mode) {
        return new Review(id, kind, harnessName, model, thinking, project, addDirs, mode, title, runDir, session, turns, plan);
    }

    Review withSession(String s) {
        return new Review(id, kind, harnessName, model, thinking, project, addDirs, ide, title, runDir, s, turns, plan);
    }
}
