package xr.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/// `xr list`, `status`, `result` and `calib` on a log written before turns ran as units give the output the release before this change gave (fixtures/legacy/golden, captured with that release), and still do once new-style events of another session follow them in the log.
class LegacyOutputTest {
    static Path fixtures() throws Exception {
        return Path.of(LegacyOutputTest.class.getResource("/fixtures/legacy").toURI());
    }

    /// Runs xr in its own JVM with the state directory under `home`, returning `exit=<code>` and stdout, with `home` written as __STATE__.
    static String xr(Path home, String... args) throws Exception {
        var cmd = new ArrayList<>(List.of(Env.java(), "-cp", Env.classpath(), "xr.Xr"));
        cmd.addAll(List.of(args));
        var pb = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.environment().put("XDG_STATE_HOME", home.toString());
        pb.environment().put("XDG_CONFIG_HOME", home.resolve("config").toString());
        var p = pb.start();
        var out = new String(p.getInputStream().readAllBytes());
        return "exit=" + p.waitFor() + "\n" + out.replace(home.toString(), "__STATE__");
    }

    static Path state(Path home) throws Exception {
        var src = fixtures().resolve("state");
        try (Stream<Path> files = Files.walk(src)) {
            for (var p : files.toList()) {
                var target = home.resolve(src.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(target);
                else Files.writeString(target, Files.readString(p).replace("__STATE__", home.toString()));
            }
        }
        return home;
    }

    static final List<List<String>> COMMANDS = List.of(
            List.of("list", "list"), List.of("status-r-review", "status", "r-review"), List.of("status-r-plan", "status", "r-plan"),
            List.of("status-r-impl", "status", "r-impl"), List.of("status-r-chore", "status", "r-chore"), List.of("result-r-review", "result", "r-review"),
            List.of("result-r-plan", "result", "r-plan"), List.of("result-r-impl", "result", "r-impl"), List.of("result-r-chore", "result", "r-chore"),
            List.of("result-r-review-t1", "result", "r-review", "--turn", "1"), List.of("result-json-r-review", "result", "r-review", "--json"),
            List.of("result-json-r-plan", "result", "r-plan", "--json"), List.of("calib", "calib"));

    static String golden(String name) throws Exception {
        return Files.readString(fixtures().resolve("golden/" + name + ".txt"));
    }

    @Test
    void aLegacyLogReadsAsBefore(@TempDir Path home) throws Exception {
        state(home);
        for (var c : COMMANDS) {
            assertEquals(golden(c.getFirst()), xr(home, c.subList(1, c.size()).toArray(String[]::new)), String.join(" ", c));
        }
    }

    @Test
    void aMixedLogReadsTheOldSessionsAsBefore(@TempDir Path home) throws Exception {
        state(home);
        var run = Files.createDirectories(home.resolve("xr/runs/r-new"));
        var lines = List.of(
                "{\"ev\":\"launch\",\"id\":\"r-new\",\"turn\":1,\"ts\":\"2026-11-10T10:00:00Z\",\"unit\":\"xr-r-new-t1.service\",\"spec\":\"" + run
                        + "/turn-1-spec.json\",\"specSha256\":\"" + "0".repeat(64) + "\",\"addDirs\":[],\"thinking\":\"low\",\"ide\":\"off\",\"model\":\"m\","
                        + "\"project\":\"" + home + "/proj\",\"title\":\"new one\",\"runDir\":\"" + run + "\",\"kind\":\"impl\",\"harness\":\"omp\"}",
                "{\"ev\":\"start\",\"id\":\"r-new\",\"turn\":1,\"ts\":\"2026-11-10T10:00:01Z\",\"pid\":1,\"invocation\":\"abc\",\"log\":\"" + run + "/turn-1.jsonl\"}",
                "{\"ev\":\"harness-exit\",\"id\":\"r-new\",\"turn\":1,\"ts\":\"2026-11-10T10:05:00Z\",\"exit\":0,\"killed\":false}",
                "{\"ev\":\"end\",\"id\":\"r-new\",\"turn\":1,\"ts\":\"2026-11-10T10:05:01Z\",\"status\":\"done\",\"exit\":0,\"session\":\"omp-9\"}");
        Files.writeString(home.resolve("xr/reviews.jsonl"), String.join("\n", lines) + "\n", java.nio.file.StandardOpenOption.APPEND);
        for (var c : COMMANDS) {
            var expected = golden(c.getFirst());
            var actual = xr(home, c.subList(1, c.size()).toArray(String[]::new));
            if (c.getFirst().equals("list")) {
                assertEquals(expected, actual.lines().filter(l -> !l.startsWith("r-new")).map(l -> l + "\n").reduce("", String::concat), "list");
                assertTrue(actual.contains("r-new  impl   done     turns=1  m  new one"), actual);
            } else {
                assertEquals(expected, actual, String.join(" ", c));
            }
        }
    }
}
