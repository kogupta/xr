package xr;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

record Omp() implements Harness {
    public String name() {
        return "omp";
    }

    public ModelCatalog catalog() throws IOException, InterruptedException {
        return ModelCatalog.load();
    }

    public boolean supportsIde() {
        return true;
    }

    public List<String> command(Review review, int n, Path runDir, String message, String thinking, String maxTime, boolean ide)
            throws IOException {
        var cmd = new ArrayList<>(List.of("omp", "-p", "--mode", "json",
                "--model", review.model(), "--thinking", thinking,
                "--config", runDir.resolve("overlay.yml").toString(),
                "--append-system-prompt", Files.readString(runDir.resolve("nudge.md")),
                "--max-time", maxTime));
        for (var d : review.addDirs().isEmpty() ? new String[0] : review.addDirs().split(",")) {
            cmd.addAll(List.of("--add-dir", d));
        }
        // Each run keeps its omp session in its own directory: in print mode omp otherwise continues the newest session for the working directory, so a new review or impl run landed inside the previous run's conversation (seen 2026-10-01). Runs created before this change have no such directory and keep resuming from omp's default one.
        var sessions = runDir.resolve("sessions");
        if (n == 1 || Files.isDirectory(sessions)) {
            Files.createDirectories(sessions);
            cmd.addAll(List.of("--session-dir", sessions.toString()));
        }
        if (review.session() != null) {
            cmd.addAll(List.of("--resume", review.session()));
        }
        cmd.add(message);
        return cmd;
    }

    public void env(Map<String, String> env, boolean ide) {
        if (ide) {
            env.put("IDEA_FACADE_INDEX_URL", IntelliJ.INDEX_URL);
            env.put("IDEA_FACADE_NATIVE_URL", IntelliJ.NATIVE_URL);
        }
    }
}
