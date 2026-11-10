package xr.cli;

import java.io.IOException;
import java.nio.file.Path;

import static java.nio.charset.StandardCharsets.UTF_8;

/// Where xr runs from: the user home, the xr home the wrapper sets, and the resources on the classpath.
public final class Env {
    private Env() {}

    public static final Path HOME = Path.of(System.getProperty("user.home"));

    /// The xr home (tools/xr), where the wrapper lives. The wrapper sets XR_HOME; it is read here, not in a static field, so that usage() still works without it.
    public static Path home() {
        var home = System.getenv("XR_HOME");
        if (home == null || home.isEmpty()) {
            throw new UserError("XR_HOME is not set; run xr through the xr wrapper (~/.local/bin/xr, see tools/xr/README.md)");
        }
        return Path.of(home);
    }

    /// The java that runs this xr: a turn's unit runs `xr run-turn` with the same one.
    public static String java() {
        return ProcessHandle.current().info().command().orElse("java");
    }

    /// The jar (or class directory) this xr runs from.
    public static String classpath() {
        try {
            return Path.of(Env.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /// A nudge template or schema from src/main/resources/xr, which the Maven build packages into xr.jar.
    public static String resource(String name) throws IOException {
        try (var in = Env.class.getResourceAsStream("/xr/" + name)) {
            if (in == null) throw new IllegalStateException("xr/" + name + " is not on the classpath; the Maven build packages src/main/resources into xr.jar");
            return new String(in.readAllBytes(), UTF_8);
        }
    }
}
