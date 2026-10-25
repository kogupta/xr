package xr;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

record Agy() implements Harness {
    public String name() {
        return "agy";
    }

    public ModelCatalog catalog() {
        throw new UserError("agy takes no thinking level (its model id carries the effort); see `xr agy-models`");
    }

    public boolean supportsIde() {
        return false;
    }

    /// agy has no system-prompt flag, so the nudge leads the first message; resumed turns go to the same conversation by id (never `-c`, which continues the workspace's newest one). `-p` takes the prompt as its value, so it comes last.
    public List<String> command(Review review, int n, Path runDir, String message, String thinking, String maxTime, boolean ide)
            throws IOException {
        var cmd = new ArrayList<>(List.of("agy", "--model", review.model(), "--output-format", "stream-json",
                "--disable-slash-commands", "--print-timeout", maxTime));
        var prompt = message;
        if (review.session() != null) {
            cmd.addAll(List.of("--conversation", review.session()));
        } else {
            prompt = Files.readString(runDir.resolve("nudge.md")) + "\n---\n\n" + message;
        }
        cmd.addAll(List.of("-p", prompt));
        return cmd;
    }

    public void env(Map<String, String> env, boolean ide) {
    }
}
