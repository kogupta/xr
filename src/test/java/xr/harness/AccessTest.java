package xr.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.cli.UserError;
import xr.ide.Ide;
import xr.model.Effort;
import xr.session.Kind;
import xr.session.Review;
import xr.session.TurnSpec;
import xr.state.ReviewId;
import xr.state.SessionId;
import xr.state.TurnNo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// Each harness's command line for an impl turn under `--access edit` and `--access full`, first turn and resumed.
class AccessTest {
    @TempDir
    Path run;

    static final String BRIEF = "# Brief\n\n## Build\n\n`./mvnw verify`\n";

    List<String> command(SessionHarness harness, Kind.Access access, String model, Optional<SessionId> session) throws IOException {
        return command(harness, access, model, session, BRIEF);
    }

    List<String> command(SessionHarness harness, Kind.Access access, String model, Optional<SessionId> session, String brief) throws IOException {
        Files.writeString(run.resolve("nudge.md"), "the nudge");
        Files.writeString(run.resolve("brief.md"), brief);
        var kind = new Kind.Impl(harness, Ide.OFF, access);
        var review = new Review(ReviewId.of("r1"), kind, model, Path.of("/repo"), List.of(), "t", run, session, new ArrayList<>());
        return harness.command(new TurnSpec.Agent(review, kind, session.isEmpty() ? TurnNo.FIRST : new TurnNo(2), "do it", Effort.HIGH, Duration.ofHours(8),
                Ide.Nav.NONE));
    }

    /// The values after `flag` up to the next `--` flag (claude's variadic lists).
    static List<String> after(List<String> cmd, String flag) {
        var out = new ArrayList<String>();
        for (int i = cmd.indexOf(flag) + 1; i < cmd.size() && !cmd.get(i).startsWith("--"); i++) out.add(cmd.get(i));
        return out;
    }

    @Test
    void codexRunsFullAccessWithoutTheSandbox() throws IOException {
        var edit = command(new Codex(), Kind.Access.EDIT, "gpt-6.1-sol", Optional.empty());
        assertEquals("workspace-write", edit.get(edit.indexOf("-s") + 1));
        var full = command(new Codex(), Kind.Access.FULL, "gpt-6.1-sol", Optional.empty());
        assertEquals("danger-full-access", full.get(full.indexOf("-s") + 1));
        var resumed = command(new Codex(), Kind.Access.FULL, "gpt-6.1-sol", Optional.of(new SessionId("thread-1")));
        assertFalse(resumed.contains("-s"));
        assertTrue(resumed.contains("sandbox_mode=\"danger-full-access\""), resumed.toString());
        var resumedEdit = command(new Codex(), Kind.Access.EDIT, "gpt-6.1-sol", Optional.of(new SessionId("thread-1")));
        assertTrue(resumedEdit.contains("sandbox_mode=\"workspace-write\""), resumedEdit.toString());
    }

    @Test
    void claudeFullAccessAllowsBashAndCommitButNotPush() throws IOException {
        var edit = command(new Claude(), Kind.Access.EDIT, "opus", Optional.empty());
        assertTrue(after(edit, "--allowedTools").contains("Bash(./mvnw verify)"));
        assertFalse(after(edit, "--allowedTools").contains("Bash"));
        assertEquals(Claude.GIT_WRITES, after(edit, "--disallowedTools"));
        assertEquals("acceptEdits", edit.get(edit.indexOf("--permission-mode") + 1));

        var noBuild = "# Brief\n\nno build section\n";
        var full = command(new Claude(), Kind.Access.FULL, "opus", Optional.empty(), noBuild);
        var allow = after(full, "--allowedTools");
        var deny = after(full, "--disallowedTools");
        assertTrue(allow.contains("Bash"), allow.toString());
        assertFalse(deny.contains("Bash(git commit:*)"), deny.toString());
        for (var kept : List.of("Bash(git push:*)", "Bash(git reset:*)", "Bash(git stash:*)", "Bash(git checkout:*)", "Bash(git rebase:*)",
                "Bash(git switch:*)", "Bash(git branch:*)", "Bash(git pull:*)", "Bash(git remote:*)", "Bash(git tag:*)", "Bash(git commit --amend:*)")) {
            assertTrue(deny.contains(kept), kept);
        }
        // exact prefixes only: a glob before the subcommand would deny commits whose message names it
        assertTrue(deny.stream().noneMatch(d -> d.startsWith("Bash(git -")), deny.toString());
        assertTrue(deny.stream().filter(d -> !d.equals("Bash(git * --output*)")).noneMatch(d -> d.startsWith("Bash(git *")), deny.toString());
        // a lane commits and merges its base into the current branch
        assertTrue(deny.stream().noneMatch(d -> d.contains("merge") || d.equals("Bash(git commit:*)")), deny.toString());
        assertEquals("acceptEdits", full.get(full.indexOf("--permission-mode") + 1));
        assertEquals("Read,Grep,Glob,Bash,Edit,Write,NotebookEdit", full.get(full.indexOf("--tools") + 1));
        // an edit impl still needs the brief's build command
        assertThrows(UserError.class, () -> command(new Claude(), Kind.Access.EDIT, "opus", Optional.empty(), noBuild));
    }

    @Test
    void ompAndZcodeAlreadyRunAnImplWithTheirFullToolSet() throws IOException {
        assertEquals(command(new Omp(), Kind.Access.EDIT, "p/m", Optional.empty()), command(new Omp(), Kind.Access.FULL, "p/m", Optional.empty()));
        var omp = command(new Omp(), Kind.Access.FULL, "p/m", Optional.empty());
        assertTrue(omp.stream().noneMatch(a -> a.startsWith("--tools")), omp.toString());
        assertEquals("28800s", omp.get(omp.indexOf("--max-time") + 1));
        var zcode = command(new Zcode(), Kind.Access.FULL, "p/m", Optional.empty());
        assertEquals(command(new Zcode(), Kind.Access.EDIT, "p/m", Optional.empty()), zcode);
        assertFalse(zcode.contains("--disallowed-tools"), zcode.toString());
    }

    @Test
    void fullAccessRefusesStrict() {
        for (var harness : List.<SessionHarness>of(new Omp(), new Claude())) {
            var e = assertThrows(UserError.class, () -> new Kind.Impl(harness, Ide.STRICT, Kind.Access.FULL));
            assertEquals("--access full needs the shell that --ide strict takes away; use --ide require", e.getMessage());
            assertDoesNotThrow(() -> new Kind.Impl(harness, Ide.STRICT, Kind.Access.EDIT));
        }
        // xr ask --ide strict on a full-access session is refused the same way
        assertThrows(UserError.class, () -> new Kind.Impl(new Omp(), Ide.REQUIRE, Kind.Access.FULL).withIde(Ide.STRICT));
        assertThrows(IllegalArgumentException.class, () -> Kind.agent(Kind.Name.REVIEW, new Omp(), Ide.OFF, Optional.empty(), Kind.Access.FULL));
    }
}
