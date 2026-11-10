package xr.harness;

import xr.ide.Ide;
import xr.session.TurnSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public record Agy() implements ChoreHarness {
    public String name() {
        return "agy";
    }

    /// agy has no system-prompt flag, so the nudge leads the first message; resumed turns go to the same conversation by id (never `-c`, which continues the workspace's newest one). `-p` takes the prompt as its value, so it comes last.
    public List<String> command(TurnSpec.Chore turn) throws IOException {
        var review = turn.review();
        var cmd = new ArrayList<>(List.of("agy", "--model", review.model(), "--output-format", "stream-json",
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

    public void env(Map<String, String> env, Ide.Nav nav) {
    }
}
