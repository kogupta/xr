package xr.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// The recorded turn logs under fixtures/claude and fixtures/codex, read the way `xr result` and `xr status` read a turn.
class TurnLogFixtureTest {
    static Path fixtureDir(String harness) throws URISyntaxException {
        return Path.of(TurnLogFixtureTest.class.getResource("/fixtures/" + harness + "/turn-1.jsonl").toURI()).getParent();
    }

    @Test
    void claudeStreamJson() throws Exception {
        var r = new Claude().parse(fixtureDir("claude"), 1);
        assertEquals(Optional.of("26aeec87-e393-4758-a9b1-474c4b22dfb2"), r.sessionId());
        assertEquals("OK", r.finalText());
        assertEquals(List.of("Bash: git log --oneline -1"), r.toolCalls());
        assertEquals(Optional.empty(), r.structured());
    }

    @Test
    void codexJson() throws Exception {
        var r = new Codex().parse(fixtureDir("codex"), 1);
        assertEquals(Optional.of("01a16d89-af67-7a90-b7ae-373bb4e2df2d"), r.sessionId());
        assertEquals("OK", r.finalText());
        assertEquals(List.of(), r.toolCalls());
    }

    @Test
    void aMissingOrHalfWrittenLogIsEmpty(@TempDir Path run) throws IOException {
        assertEquals("", new Claude().parse(run, 1).finalText());
        Files.writeString(run.resolve("turn-2.jsonl"), "{\"type\":\"thread.started\",\"thread_id\":\"t\"}\n{\"type\":\"item.compl");
        var r = new Codex().parse(run, 2);
        assertEquals(Optional.of("t"), r.sessionId());
        assertEquals("", r.finalText());
    }

    @Test
    void anEventWithNothingToExtractStillCountsAsParsed(@TempDir Path run) throws IOException {
        Files.writeString(run.resolve("turn-1.jsonl"), "{\"type\":\"error\",\"message\":\"stream disconnected\"}\n");
        for (SessionHarness h : List.of(new Claude(), new Codex(), new Omp())) {
            var r = h.parse(run, 1);
            assertTrue(r.parsedEvents(), h.name());
            assertEquals(Optional.empty(), r.sessionId(), h.name());
        }
        Files.writeString(run.resolve("turn-2.jsonl"), "Error: not logged in\n");
        for (SessionHarness h : List.of(new Claude(), new Codex(), new Omp())) assertFalse(h.parse(run, 2).parsedEvents(), h.name());
        assertFalse(new Claude().parse(run, 3).parsedEvents(), "no log at all");
    }

    @Test
    void claudeStructuredOutputIsKept(@TempDir Path run) throws IOException {
        Files.writeString(run.resolve("turn-1.jsonl"), """
                {"type":"result","session_id":"s","result":"prose","structured_output":{"verdict":"AGREE","summary":"ok","findings":[]}}
                """);
        var r = new Claude().parse(run, 1);
        assertEquals("prose", r.finalText());
        assertTrue(r.structured().isPresent());
    }

    @Test
    void harnessNames() {
        for (var name : HarnessName.values()) {
            assertEquals(name, name.harness().id());
            assertEquals(name.key(), name.harness().name());
            assertEquals(name, HarnessName.parse(name.key()));
        }
        assertThrows(xr.cli.UserError.class, () -> HarnessName.parse("gemini"));
        assertEquals(new Agy(), SessionHarness.named("agy"));
    }

    @Test
    void ideModesEachHarnessRefuses() {
        for (var mode : xr.ide.Ide.values()) {
            assertTrue(new Omp().refuses(mode).isEmpty());
            assertTrue(new Claude().refuses(mode).isEmpty());
        }
        assertEquals(List.of(xr.ide.Ide.STRICT), modesRefused(new Codex()));
        assertEquals(List.of(xr.ide.Ide.REQUIRE, xr.ide.Ide.STRICT), modesRefused(new Zcode()));
        assertEquals(List.of(xr.ide.Ide.REQUIRE, xr.ide.Ide.STRICT), modesRefused(new Agy()));
    }

    static List<xr.ide.Ide> modesRefused(SessionHarness h) {
        return java.util.Arrays.stream(xr.ide.Ide.values()).filter(m -> h.refuses(m).isPresent()).toList();
    }
}
