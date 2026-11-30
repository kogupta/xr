package xr.cli;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/// xr in its own JVM with its state and config directories under a temporary `home`, as the CLI tests run it: never the real state.
record XrProcess(Path home) {
    record Run(int exit, String out, String err) {}

    static final String ORCHESTRATOR = "11111111-2222-3333-4444-555555555555";

    Path state() {
        return home.resolve("state/xr");
    }

    Path config() {
        return home.resolve("config/xr");
    }

    Run run(Map<String, String> env, String stdin, String... args) throws Exception {
        var out = Files.createTempFile(home, "out", ".txt");
        var err = Files.createTempFile(home, "err", ".txt");
        var pb = builder(env, args).redirectOutput(out.toFile()).redirectError(err.toFile());
        var p = pb.start();
        try (var in = p.getOutputStream()) {
            in.write(stdin.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("xr " + String.join(" ", args) + " did not finish within 120s");
        }
        return new Run(p.exitValue(), Files.readString(out), Files.readString(err));
    }

    ProcessBuilder builder(Map<String, String> env, String... args) {
        var cmd = new ArrayList<>(List.of(Env.java(), "-cp", Env.classpath(), "xr.Xr"));
        cmd.addAll(List.of(args));
        var pb = new ProcessBuilder(cmd).directory(home.toFile());
        var e = pb.environment();
        List.of("XR_TEST_HALT_AT", "XR_DRY_RUN", "XR_STALL_S", "XR_NO_IDE", "XR_FAKE_HARNESS", "XR_OWNER", "XR_GENERATION", "XR_LINEAGE", "XR_CALLER").forEach(e::remove);
        e.put("XDG_STATE_HOME", home.resolve("state").toString());
        e.put("XDG_CONFIG_HOME", home.resolve("config").toString());
        e.put("CLAUDE_CODE_SESSION_ID", ORCHESTRATOR);
        e.putAll(env);
        return pb;
    }

    Run run(String... args) throws Exception {
        return run(Map.of(), "", args);
    }
}
