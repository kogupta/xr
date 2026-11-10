package xr.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/// `xr tail`'s digest of the recorded turn logs: tool calls and assistant messages in order, one line each, per harness parser.
class DigestTest {
    static Path dir(String harness) throws Exception {
        return Path.of(DigestTest.class.getResource("/fixtures/envelope/" + harness + "/turn-1.jsonl").toURI()).getParent();
    }

    static void oneLineEach(List<String> lines) {
        assertFalse(lines.isEmpty());
        for (var l : lines) {
            assertTrue(l.startsWith("tool  ") || l.startsWith("say   "), l);
            assertFalse(l.contains("\n"), l);
            assertTrue(l.length() <= 6 + 201, l);
        }
    }

    @Test
    void omp() throws Exception {
        var lines = new Omp().digest(dir("omp"), 1);
        oneLineEach(lines);
        assertEquals("tool  read", lines.getFirst());
        assertTrue(lines.getLast().startsWith("say   Report text."));
    }

    @Test
    void claudeCodexZcodeAndAgy() throws Exception {
        for (var h : List.<Harness>of(new Claude(), new Codex(), new Zcode(), new Agy())) {
            var name = h.name();
            oneLineEach(h.digest(dir(name), 1));
        }
        assertTrue(new Claude().digest(TurnLogFixtureTest.fixtureDir("claude"), 1).contains("tool  Bash: git log --oneline -1"));
        assertEquals(List.of("say   OK"), new Codex().digest(TurnLogFixtureTest.fixtureDir("codex"), 1));
    }

    @Test
    void aMissingLogIsEmpty(@TempDir Path run) throws Exception {
        assertEquals(List.of(), new Claude().digest(run, 1));
        assertEquals(List.of(), new Omp().digest(run, 1));
        assertEquals(List.of(), new Codex().digest(run, 1));
    }

    @Test
    void longTextIsCut(@TempDir Path run) throws Exception {
        Files.writeString(run.resolve("turn-1.jsonl"), "{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\""
                + "word ".repeat(100) + "\"}]}}\n");
        var line = new Omp().digest(run, 1).getFirst();
        assertTrue(line.endsWith("…") && line.length() == 6 + 201, line);
    }
}
