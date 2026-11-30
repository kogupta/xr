package xr.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.harness.Agy;
import xr.harness.Claude;
import xr.harness.Codex;
import xr.harness.HarnessName;
import xr.harness.Omp;
import xr.harness.Zcode;
import xr.ide.Ide;
import xr.model.Effort;
import xr.model.ModelArg;
import xr.plan.PlanSpec;
import xr.session.Kind;
import xr.state.TurnNo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class SessionArgsTest {
    @TempDir
    Path project;

    Flags session(String... args) {
        return Flags.parse(List.of(args), Commands.SESSION_FLAGS, "plan");
    }

    @Test
    void flags() {
        var f = Flags.parse(List.of("--model", "m", "--json", "pos", "--turn=3", "two"), "model", "json", "turn");
        assertEquals(Optional.of("m"), f.get("model"));
        assertEquals(Optional.of("true"), f.get("json"));
        assertEquals(Optional.of("3"), f.get("turn"));
        assertEquals(List.of("pos", "two"), f.positional());
        assertThrows(UserError.class, () -> Flags.parse(List.of("--modle", "m"), "model"), "a typo is an error, not an unused flag");
        assertThrows(UserError.class, () -> Flags.parse(List.of("--model"), "model"), "a flag without its value");
        assertThrows(UserError.class, () -> f.required("project", "hint"));
    }

    @Test
    void durationsAndTurnNumbers() {
        assertEquals(Duration.ofSeconds(90), Args.maxTime("90s"));
        assertEquals(Duration.ofMinutes(45), Args.maxTime("45m"));
        assertEquals(Duration.ofHours(2), Args.maxTime("2h"));
        for (var bad : List.of("45", "m", "1.5h", "-3m", "0s", "99999999999999999999h", "1001h", "45 m")) {
            assertThrows(UserError.class, () -> Args.maxTime(bad), bad);
        }
        assertEquals(new TurnNo(2), Args.turnNumber("2"));
        assertThrows(UserError.class, () -> Args.turnNumber("0"));
        assertThrows(UserError.class, () -> Args.turnNumber("two"));
    }

    @Test
    void addDirsMustBeExistingAbsoluteDirectories() throws IOException {
        var sub = Files.createDirectories(project.resolve("sub"));
        assertEquals(List.of(project, sub), Args.addDirs(project + "," + sub));
        assertThrows(UserError.class, () -> Args.addDirs("relative/dir"));
        assertThrows(UserError.class, () -> Args.addDirs(project.resolve("missing").toString()));
    }

    @Test
    void modelArgs() {
        assertEquals(new ModelArg.Bare("openai-codex/gpt-6.1-sol"), ModelArg.parse("openai-codex/gpt-6.1-sol"));
        assertEquals(new ModelArg.Bare("provider/acct:x"), ModelArg.parse("provider/acct:x"), "a colon after a slash is part of the id");
        assertThrows(UserError.class, () -> ModelArg.parse("account:x/y"), "a colon before any slash names a harness");
        assertEquals(new ModelArg.Prefixed(HarnessName.CLAUDE, "opus"), ModelArg.parse("claude:opus"));
        assertEquals(new ModelArg.Prefixed(HarnessName.OMP, "account:zai/GLM-5.3"), ModelArg.parse("omp:account:zai/GLM-5.3"));
        assertThrows(UserError.class, () -> ModelArg.parse("gemini:pro"));
        assertThrows(UserError.class, () -> ModelArg.parse("claude:"));
        assertInstanceOf(Omp.class, ModelArg.forSession("openai-codex/gpt-6.1-sol").harness(), "a bare id runs in omp");
        assertInstanceOf(Codex.class, ModelArg.forSession("codex:gpt-6.1-sol").harness());
        assertInstanceOf(Agy.class, ModelArg.forSession("agy:gemini").harness());
        assertEquals("gemini-3.8-flash-medium", ModelArg.forChore("agy:gemini-3.8-flash-medium").model());
        assertEquals("gemini-3.8-flash-medium", ModelArg.forChore("gemini-3.8-flash-medium").model());
        assertThrows(UserError.class, () -> ModelArg.forChore("claude:opus"));
    }

    @Test
    void enumsParseTheirKeys() {
        assertEquals(Effort.XHIGH, Effort.parse("xhigh"));
        assertThrows(UserError.class, () -> Effort.parse("HIGH"));
        assertEquals(Ide.STRICT, Ide.parse("strict"));
        assertThrows(UserError.class, () -> Ide.parse("maybe"));
        for (var n : Kind.Name.values()) assertEquals(Optional.of(n), Kind.Name.of(n.key()));
    }

    @Test
    void startParsesIntoAKind() throws IOException {
        var a = SessionArgs.Start.parse(session("--model", "codex:gpt-6.1-sol", "--thinking", "high", "--project", project.toString(), "--ide", "require",
                "--max-time", "20m", "--title", "T", "brief.md"), Kind.Name.REVIEW);
        assertEquals(new Kind.Review(new Codex(), Ide.REQUIRE), a.kind());
        assertEquals("gpt-6.1-sol", a.model());
        assertEquals(Effort.HIGH, a.thinking());
        assertEquals(Duration.ofMinutes(20), a.maxTime());
        assertEquals(Optional.of("T"), a.title());
        var impl = SessionArgs.Start.parse(session("--model", "claude:opus", "--thinking", "max", "--project", project.toString(), "-"), Kind.Name.IMPL);
        assertEquals(new Kind.Impl(new Claude(), Ide.AUTO), impl.kind());
        assertEquals(Duration.ofMinutes(90), impl.maxTime(), "impl defaults to 90m");
    }

    @Test
    void implTakesAnAccess() {
        var base = List.of("--model", "codex:gpt-6.1-sol", "--thinking", "high", "--project", project.toString());
        var impl = Flags.parse(List.of(concat(base, "--access", "full", "--max-time", "8h", "b.md")), Commands.SESSION_FLAGS, "access");
        var full = SessionArgs.Start.parse(impl, Kind.Name.IMPL);
        assertEquals(new Kind.Impl(new Codex(), Ide.AUTO, Kind.Access.FULL), full.kind());
        assertEquals(Duration.ofHours(8), full.maxTime(), "a lane's 8h is under the --max-time cap");
        var plain = SessionArgs.Start.parse(Flags.parse(List.of(concat(base, "b.md")), Commands.SESSION_FLAGS, "access"), Kind.Name.IMPL);
        assertEquals(Kind.Access.EDIT, ((Kind.Impl) plain.kind()).access(), "edit is the default");
        assertThrows(UserError.class, () -> SessionArgs.Start.parse(Flags.parse(List.of(concat(base, "--access", "root", "b.md")), Commands.SESSION_FLAGS, "access"),
                Kind.Name.IMPL));
        var strict = assertThrows(UserError.class, () -> SessionArgs.Start.parse(Flags.parse(List.of("--model", "claude:opus", "--thinking", "high", "--project",
                project.toString(), "--access", "full", "--ide", "strict", "b.md"), Commands.SESSION_FLAGS, "access"), Kind.Name.IMPL));
        assertEquals("--access full needs the shell that --ide strict takes away; use --ide require", strict.getMessage());
    }

    @Test
    void onlyImplTakesAccess(@TempDir Path home) throws Exception {
        var xr = new XrProcess(home);
        var brief = Files.writeString(home.resolve("b.md"), "brief");
        var model = List.of("--model", "claude:opus", "--thinking", "high", "--project", project.toString(), "--access", "full");
        for (var verb : List.of("start", "plan")) {
            var r = xr.run(concat(List.of(verb), concat(model, brief.toString())));
            assertEquals(2, r.exit(), verb + ": " + r.err());
            assertTrue(r.err().contains("unknown flag --access"), r.err());
        }
        for (var args : List.of(List.of("chore", "--project", project.toString(), "--access", "full", brief.toString()),
                List.of("ask", "r1", "msg", "--access", "full"))) {
            var r = xr.run(args.toArray(String[]::new));
            assertEquals(2, r.exit(), args + ": " + r.err());
            assertTrue(r.err().contains("unknown flag --access"), r.err());
        }
        var strict = xr.run(concat(List.of("impl"), concat(model, "--ide", "strict", brief.toString())));
        assertEquals(2, strict.exit(), strict.err());
        assertTrue(strict.err().contains("--access full needs the shell"), strict.err());
    }

    @Test
    void removedCommandsAndWaitFlagAreUsageErrors(@TempDir Path home) throws Exception {
        var xr = new XrProcess(home);
        assertEquals(2, xr.run("comm" + "ittee").exit());
        assertEquals(2, xr.run("verdict" + "-check").exit());
        assertEquals(2, xr.run("wait", "x", "--sta" + "ll", "1m").exit());
    }

    @Test
    void aPlanReadsItsPlanFileAndAddsItsDirectory(@TempDir Path elsewhere) throws IOException {
        var planFile = Files.writeString(elsewhere.resolve("PLAN.md"), Files.readString(Path.of("docs/plans/plan-check.md")));
        var a = SessionArgs.Start.parse(session("--model", "claude:opus", "--thinking", "high", "--project", project.toString(), "--plan", planFile.toString(),
                "b.md"), Kind.Name.PLAN);
        assertEquals(new Kind.Plan(new Claude(), Ide.AUTO, new PlanSpec(planFile)), a.kind());
        assertEquals(List.of(elsewhere), a.addDirs());
        assertThrows(UserError.class, () -> SessionArgs.Start.parse(session("--model", "claude:opus", "--thinking", "high", "--project", project.toString(), "b.md"),
                Kind.Name.PLAN), "--plan is required");
        assertThrows(UserError.class, () -> SessionArgs.Start.parse(session("--model", "claude:opus", "--thinking", "high", "--project", project.toString(),
                "--plan", elsewhere.resolve("none.md").toString(), "b.md"), Kind.Name.PLAN));
    }

    @Test
    void combinationsXrCannotRunAreRefusedAtParse() {
        var base = List.of("--thinking", "high", "--project", project.toString());
        var strictCodex = assertThrows(UserError.class, () -> SessionArgs.Start.parse(session(concat(base, "--model", "codex:m", "--ide", "strict", "b.md")),
                Kind.Name.REVIEW));
        assertEquals("--ide strict cannot take the shell away from codex; use --ide require", strictCodex.getMessage());
        for (var mode : List.of("require", "strict")) {
            assertThrows(UserError.class, () -> SessionArgs.Start.parse(session(concat(base, "--model", "zcode:p/m", "--ide", mode, "b.md")), Kind.Name.IMPL), mode);
        }
        assertThrows(UserError.class, () -> SessionArgs.Start.parse(session(concat(base, "--model", "claude:opus", "a.md", "b.md")), Kind.Name.REVIEW),
                "one brief");
        assertThrows(UserError.class, () -> SessionArgs.Start.parse(session("--model", "claude:opus", "--thinking", "high", "--project", "relative", "b.md"),
                Kind.Name.REVIEW));
        assertThrows(UserError.class, () -> SessionArgs.Start.parse(session("--model", "claude:opus", "--thinking", "warm", "--project", project.toString(), "b.md"),
                Kind.Name.REVIEW));
        // a chore command has no --thinking or --ide flag at all
        assertThrows(UserError.class, () -> Flags.parse(List.of("--thinking", "high"), "model", "project", "title", "max-time"));
    }

    @Test
    void agyLaunchRefusalsRecordNoSession(@TempDir Path home) throws Exception {
        var xr = new XrProcess(home);
        var brief = Files.writeString(home.resolve("b.md"), "brief");
        var base = List.of("--model", "agy:gemini-4-neon", "--thinking", "medium", "--project", project.toString());
        for (var verb : List.of("start", "plan")) {
            var result = xr.run(concat(List.of(verb), concat(base, brief.toString())));
            assertEquals(2, result.exit(), result.err());
            assertTrue(result.err().contains("agy runs implementation sessions and chores"), result.err());
        }
        var full = xr.run(concat(List.of("impl"), concat(base, "--access", "full", brief.toString())));
        assertEquals(2, full.exit(), full.err());
        assertTrue(full.err().contains("--access full is not supported by agy"), full.err());
        for (var mode : List.of("require", "strict")) {
            var result = xr.run(concat(List.of("impl"), concat(base, "--ide", mode, brief.toString())));
            assertEquals(2, result.exit(), result.err());
            assertTrue(result.err().contains("the agy harness has no IDE facade wiring yet"), result.err());
        }
        var log = xr.state().resolve("reviews.jsonl");
        assertTrue(!Files.exists(log) || Files.readString(log).isBlank(), "no session was recorded");
        assertFalse(Files.exists(xr.state().resolve("runs")), "no run directory was created");
        var parsed = SessionArgs.Start.parse(session(concat(base, brief.toString())), Kind.Name.IMPL);
        assertEquals(new Kind.Impl(new Agy(), Ide.AUTO), parsed.kind());
    }

    @Test
    void agyModelsListsSessionLevelsAndKeepsRawChoreIds(@TempDir Path home) throws Exception {
        var cache = Files.createDirectories(home.resolve("cache/xr"));
        Files.writeString(cache.resolve("models-agy.json"), """
                [{"id":"gemini-4-neon-low","thinking":[]},{"id":"gemini-4-neon-medium","thinking":[]},
                 {"id":"gemini-pro-orchestrator","thinking":[]}]
                """);
        var xr = new XrProcess(home);
        var env = java.util.Map.of("XDG_CACHE_HOME", home.resolve("cache").toString());
        var models = xr.run(env, "", "models", "--harness", "agy");
        assertEquals(0, models.exit(), models.err());
        assertEquals("gemini-4-neon  thinking: low,medium\n", models.out());
        var raw = xr.run(env, "", "agy-models");
        assertEquals(0, raw.exit(), raw.err());
        assertEquals("gemini-4-neon-low\ngemini-4-neon-medium\ngemini-pro-orchestrator\n", raw.out());
    }

    @Test
    void choreArgs() {
        var c = SessionArgs.Chore.parse(Flags.parse(List.of("--project", project.toString(), "b.md"), "model", "project", "title", "max-time"));
        assertEquals("gemini-3.8-flash-medium", c.model());
        assertEquals(Duration.ofMinutes(30), c.maxTime());
    }

    @Test
    void askOverridesFitTheSessionKind() {
        var thinking = SessionArgs.Ask.parse(Flags.parse(List.of("r1", "msg", "--thinking", "low"), "thinking", "add-dir", "max-time", "ide"));
        assertEquals(Optional.of("r1"), thinking.id());
        assertThrows(UserError.class, () -> thinking.forKind(new Kind.Chore()));
        var ide = SessionArgs.Ask.parse(Flags.parse(List.of("msg", "--ide", "strict"), "thinking", "add-dir", "max-time", "ide"));
        assertEquals(Optional.empty(), ide.id());
        assertThrows(UserError.class, () -> ide.forKind(new Kind.Chore()));
        assertThrows(UserError.class, () -> ide.forKind(new Kind.Review(new Codex(), Ide.AUTO)), "strict on codex");
        assertThrows(UserError.class, () -> ide.forKind(new Kind.Review(new Zcode(), Ide.AUTO)), "strict on zcode");
        var turn = (SessionArgs.Ask.Turn.Agent) ide.forKind(new Kind.Review(new Claude(), Ide.OFF));
        assertEquals(Ide.STRICT, turn.kind().ide());
        assertEquals(Optional.empty(), turn.thinking());
        var keep = (SessionArgs.Ask.Turn.Agent) thinking.forKind(new Kind.Impl(new Omp(), Ide.REQUIRE));
        assertEquals(Ide.REQUIRE, keep.kind().ide(), "ask keeps the session's ide mode");
        assertEquals(Optional.of(Effort.LOW), keep.thinking());
        assertInstanceOf(SessionArgs.Ask.Turn.Chore.class, SessionArgs.Ask.parse(Flags.parse(List.of("msg"), "thinking")).forKind(new Kind.Chore()));
        assertThrows(UserError.class, () -> SessionArgs.Ask.parse(Flags.parse(List.of(), "thinking")));
        assertThrows(UserError.class, () -> SessionArgs.Ask.parse(Flags.parse(List.of("a", "b", "c"), "thinking")));
    }

    static String[] concat(List<String> base, String... more) {
        var all = new java.util.ArrayList<>(base);
        all.addAll(List.of(more));
        return all.toArray(String[]::new);
    }
}
