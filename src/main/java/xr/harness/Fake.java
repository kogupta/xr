package xr.harness;

import xr.cli.Env;
import xr.ide.Ide;
import xr.model.Effort;
import xr.model.Model;
import xr.model.ModelCatalog;
import xr.session.Review;
import xr.session.TurnSpec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/// The scripted harness of the end-to-end tests: `--model fake:<abs script.json>`, accepted only with XR_FAKE_HARNESS=1 ([#check]). Its command runs [FakeWorker] in a JVM of its own with the script and the turn number, and `--resume <session>` on a resumed turn; it writes its turn log in omp's format, so the default parser reads it. It streams its log, so stall detection applies.
public record Fake() implements SessionHarness, ChoreHarness {
    public String name() {
        return "fake";
    }

    /// Refuses the fake harness unless XR_FAKE_HARNESS=1.
    public static void check() {
        if (!"1".equals(System.getenv("XR_FAKE_HARNESS"))) throw new xr.cli.UserError("the fake harness runs only with XR_FAKE_HARNESS=1 (tests)");
    }

    public ModelCatalog catalog() {
        return new ModelCatalog(List.of());
    }

    /// Any script path with any thinking level.
    @Override
    public Model resolve(String model, Effort thinking) {
        check();
        if (!Path.of(model).isAbsolute()) throw new xr.cli.UserError("fake: takes the absolute path of a script, got: " + model);
        return new Model(model, Arrays.asList(Effort.values()));
    }

    public List<String> command(TurnSpec.Agent turn) {
        return argv(turn.review(), turn.n().value());
    }

    public List<String> command(TurnSpec.Chore turn) {
        return argv(turn.review(), turn.n().value());
    }

    static List<String> argv(Review review, int n) {
        var cmd = new ArrayList<>(List.of(Env.java(), "-cp", Env.classpath(), FakeWorker.class.getName(), review.model(), String.valueOf(n)));
        review.session().ifPresent(s -> cmd.addAll(List.of("--resume", s.value())));
        return cmd;
    }

    public void env(Map<String, String> env, Ide.Nav nav) {
    }
}
