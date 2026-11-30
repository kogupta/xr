package xr.harness;

import xr.ide.Ide;
import xr.model.ModelCatalog;
import xr.session.TurnSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public record Agy() implements ChoreHarness, SessionHarness {
    public String name() {
        return "agy";
    }

    public ModelCatalog catalog() throws IOException, InterruptedException {
        return AgyModels.catalog(AgyModels.load());
    }

    public List<String> command(TurnSpec.Agent turn) throws IOException {
        return command(turn, turn.review().model() + "-" + turn.thinking().key());
    }

    public List<String> command(TurnSpec.Chore turn) throws IOException {
        return command(turn, turn.review().model());
    }

    /// agy has no system-prompt flag, so the nudge leads the first message; resumed turns go to the same conversation by id (never `-c`, which continues the workspace's newest one). `-p` takes the prompt as its value, so it comes last.
    private List<String> command(TurnSpec turn, String model) throws IOException {
        var review = turn.review();
        var cmd = new ArrayList<>(List.of("agy", "--model", model, "--output-format", "stream-json",
                "--disable-slash-commands", "--print-timeout", turn.maxTimeArg()));
        var prompt = turn.message();
        if (review.session().isPresent()) {
            cmd.addAll(List.of("--conversation", review.session().get().value()));
        } else {
            prompt = Files.readString(turn.runDir().resolve("nudge.md")) + "\n---\n\n" + turn.message();
        }
        cmd.addAll(List.of("-p", prompt));
        return cmd;
    }

    public Optional<String> refuses(Ide mode) {
        return mode == Ide.REQUIRE || mode == Ide.STRICT
                ? Optional.of("--ide " + mode.key() + ": the agy harness has no IDE facade wiring yet; use --ide auto or off") : Optional.empty();
    }

    public void env(Map<String, String> env, Ide.Nav nav) {
    }
}
