package xr.process;

import xr.cli.UserError;

import java.io.File;
import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/// Short external commands whose output xr needs, such as `omp --help` or `git status`.
public final class Processes {
    private Processes() {}

    /// Stdout and stderr of a short helper command (`omp models`, `git rev-parse`, ...). Its output goes to a file, so a hung command cannot block the read past [#EXEC_TIMEOUT].
    public static String exec(List<String> cmd) throws IOException, InterruptedException {
        File devNull = Path.of("/dev/null").toFile();
        var out = Files.createTempFile("xr-exec", ".out");
        var p = new ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .redirectOutput(out.toFile())
                .redirectInput(Redirect.from(devNull))
                .start();
        try {
            if (!p.waitFor(EXEC_TIMEOUT.toSeconds(), java.util.concurrent.TimeUnit.SECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                throw new UserError("`" + String.join(" ", cmd) + "` did not finish within " + EXEC_TIMEOUT.toSeconds() + "s");
            }
            return Files.readString(out);
        } finally {
            p.destroyForcibly();
            Files.deleteIfExists(out);
        }
    }

    static final Duration EXEC_TIMEOUT = Duration.ofMinutes(2);
}
