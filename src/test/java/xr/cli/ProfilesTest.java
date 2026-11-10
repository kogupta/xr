package xr.cli;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.json.Json;
import xr.model.Effort;
import xr.session.Kind;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/// profiles.json, `xr profiles` and `--profile` on the launching verbs. Launches run under XR_DRY_RUN=1 in the fake harness: nothing starts.
class ProfilesTest {
    @TempDir
    Path home;
    XrProcess xr;
    Path project;
    Path brief;
    Path script;

    static final Map<String, String> DRY = Map.of("XR_DRY_RUN", "1", "XR_FAKE_HARNESS", "1");

    @BeforeEach
    void dirs() throws Exception {
        xr = new XrProcess(home);
        project = Files.createDirectories(home.resolve("proj"));
        brief = Files.writeString(home.resolve("brief.md"), "# brief\n");
        script = Files.writeString(home.resolve("script.json"), "{\"turns\":[]}");
        Files.createDirectories(xr.config());
        Files.writeString(xr.config().resolve("profiles.json"), """
                {"profiles": [
                  {"name": "fake-review", "model": "fake:%s", "thinking": "high", "kinds": ["review", "plan"], "notes": "for tests"},
                  {"name": "fake-impl", "model": "fake:%s", "thinking": "low", "kinds": ["impl"], "notes": ""},
                  {"name": "sub", "model": "cc-subagent:claude-opus-5-5", "thinking": "high", "kinds": ["review"], "notes": "recorded subagents"},
                  {"name": "chore", "model": "agy:gemini-3.8-flash-medium", "kinds": ["chore"], "notes": "agy chores"}
                ]}
                """.formatted(script, script));
    }

    @Test
    void theRulesOfAProfile() {
        var model = "codex:gpt-6.1-sol";
        assertThrows(IllegalArgumentException.class, () -> new Profiles.Profile("c", "agy:x", Optional.of(Effort.LOW), Set.of(Kind.Name.CHORE), ""));
        assertThrows(IllegalArgumentException.class, () -> new Profiles.Profile("c", "agy:x", Optional.empty(), Set.of(Kind.Name.CHORE, Kind.Name.REVIEW), ""));
        assertThrows(IllegalArgumentException.class, () -> new Profiles.Profile("r", model, Optional.empty(), Set.of(Kind.Name.REVIEW), ""));
        assertThrows(IllegalArgumentException.class, () -> new Profiles.Profile("r", "gpt-6.1-sol", Optional.of(Effort.LOW), Set.of(Kind.Name.REVIEW), ""));
        assertThrows(IllegalArgumentException.class, () -> new Profiles.Profile("R", model, Optional.of(Effort.LOW), Set.of(Kind.Name.REVIEW), ""));
        assertThrows(IllegalArgumentException.class, () -> new Profiles.Profile("r", model, Optional.of(Effort.LOW), Set.of(), ""));
        var p = new Profiles.Profile("r", "omp:openai-codex/gpt-6.1-sol", Optional.of(Effort.MEDIUM), Set.of(Kind.Name.REVIEW), "");
        assertEquals("omp", p.harness());
        assertEquals("openai-codex/gpt-6.1-sol", p.modelId());
        var dup = "{\"profiles\": [{\"name\": \"a\", \"model\": \"codex:m\", \"thinking\": \"low\", \"kinds\": [\"review\"]},"
                + " {\"name\": \"a\", \"model\": \"codex:m\", \"thinking\": \"low\", \"kinds\": [\"review\"]}]}";
        assertThrows(IllegalArgumentException.class, () -> Profiles.parse(dup));
        assertThrows(IllegalArgumentException.class, () -> Profiles.parse("{\"profiles\": [{\"name\": \"a\", \"model\": \"codex:m\", \"thinking\": \"low\", \"kinds\": [\"lint\"]}]}"));
        assertThrows(IllegalArgumentException.class, () -> Profiles.parse("[]"));
    }

    @Test
    void aProfileStandsForModelAndThinking() throws Exception {
        var r = xr.run(DRY, "", "start", "--profile", "fake-review", "--project", project.toString(), "--ide", "off", brief.toString());
        assertEquals(0, r.exit(), r.err());
        assertTrue(r.out().contains("argv: " + script), r.out());
        assertEquals(0, xr.run(DRY, "", "impl", "--profile", "fake-impl", "--project", project.toString(), "--ide", "off", brief.toString()).exit());
    }

    @Test
    void aProfileWithATypedModelOrThinkingOrAnotherKindIsRefused() throws Exception {
        var both = xr.run(DRY, "", "start", "--profile", "fake-review", "--thinking", "low", "--project", project.toString(), brief.toString());
        assertEquals(2, both.exit());
        assertTrue(both.err().contains("drop --thinking or --profile"), both.err());
        assertEquals(2, xr.run(DRY, "", "start", "--profile", "fake-review", "--model", "fake:" + script, "--project", project.toString(), brief.toString()).exit());
        var kind = xr.run(DRY, "", "impl", "--profile", "fake-review", "--project", project.toString(), brief.toString());
        assertEquals(2, kind.exit());
        assertTrue(kind.err().contains("is for plan, review, not impl") || kind.err().contains("is for review, plan, not impl"), kind.err());
        var missing = xr.run(DRY, "", "start", "--profile", "nope", "--project", project.toString(), brief.toString());
        assertEquals(2, missing.exit());
        assertTrue(missing.err().contains("no profile nope"), missing.err());
        assertEquals(2, xr.run(DRY, "", "chore", "--profile", "fake-review", "--project", project.toString(), brief.toString()).exit());
    }

    @Test
    void anAskProfileMustRunTheSessionsModel() throws Exception {
        xr.run(Map.of(), RecordTest.REVIEW, "record", "--harness", "cc-subagent", "--model", "claude-opus-5-5", "--thinking", "high", "--kind", "review",
                "--project", project.toString(), "-");
        var other = xr.run("ask", "--profile", "fake-review", "go on");
        assertEquals(2, other.exit());
        assertTrue(other.err().contains("an ask keeps the model"), other.err());
        // the session's own model gets past the profile, and the launch is then refused for a recorded session
        var same = xr.run("ask", "--profile", "sub", "go on");
        assertEquals(2, same.exit());
        assertTrue(same.err().contains("xr cannot run a turn"), same.err());
    }

    @Test
    void profilesListsCalibrationFiguresForTheModel() throws Exception {
        Files.writeString(project.resolve("A.java"), "class A {}\n");
        xr.run(Map.of(), RecordTest.REVIEW, "record", "--harness", "cc-subagent", "--model", "claude-opus-5-5", "--thinking", "high", "--kind", "review",
                "--project", project.toString(), "-");
        var text = xr.run("profiles");
        assertEquals(0, text.exit(), text.err());
        assertTrue(text.out().contains("fake-review") && text.out().contains("for tests"), text.out());
        assertTrue(text.out().lines().anyMatch(l -> l.startsWith("sub ") && l.contains("findings=1 evidence=1/1")), text.out());
        var json = (Json.Arr) Json.parse(xr.run("profiles", "--json").out().strip());
        var sub = json.items().stream().map(Json.Obj.class::cast).filter(o -> "sub".equals(o.str("name"))).findFirst().orElseThrow();
        assertEquals(1.0, ((Json.Obj) sub.get("calib")).num("findings"));
        var chore = json.items().stream().map(Json.Obj.class::cast).filter(o -> "chore".equals(o.str("name"))).findFirst().orElseThrow();
        assertNull(chore.str("thinking"));
        assertTrue(chore.get("calib") == null || chore.get("calib") instanceof Json.Null);
    }

    @Test
    void noProfilesFileListsNone() throws Exception {
        Files.delete(xr.config().resolve("profiles.json"));
        assertTrue(xr.run("profiles").out().startsWith("no profiles"));
    }
}
