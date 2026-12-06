package xr.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.friction.FrictionLog;
import xr.state.StateLog;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HelpCliTest {
    @TempDir
    Path home;

    @Test
    void fullHelpInEverySpelling() throws Exception {
        var xr = new XrProcess(home);
        for (var spelling : List.of("help", "--help", "-h")) {
            var r = xr.run(spelling);
            assertEquals(0, r.exit(), r.err());
            assertTrue(r.err().startsWith("usage:\n  xr models "), r.err());
            assertTrue(r.err().contains("  xr facade "), r.err());
        }
        assertTrue(FrictionLog.of(StateLog.in(xr.state())).read().occurrences().isEmpty());
    }

    @Test
    void everyDocumentedVerbHasHelpInEverySpelling() throws Exception {
        var xr = new XrProcess(home);
        var full = xr.run("help").err();
        var verbs = full.lines().filter(l -> l.startsWith("  xr ")).map(l -> l.strip().split("\\s+")[1]).distinct().toList();
        for (var verb : verbs) {
            for (var args : List.of(new String[]{"help", verb}, new String[]{verb, "--help"}, new String[]{verb, "-h"})) {
                var r = xr.run(args);
                assertEquals(0, r.exit(), r.err());
                assertEquals(full.lines().filter(l -> l.startsWith("  xr " + verb + " ")).findFirst().orElseThrow(), r.err().lines().findFirst().orElseThrow());
                if (verb.equals("impl")) assertTrue(r.err().contains("  xr start --model "), r.err());
                if (verb.equals("plan")) {
                    assertTrue(r.err().contains("--plan <abs path of the plan file>"), r.err());
                    assertTrue(r.err().contains("F1: accepted|rejected|superseded"), r.err());
                    assertFalse(r.err().contains("  xr models "), r.err());
                }
                if (verb.equals("start")) assertTrue(r.err().contains("auto runs without. codex takes no strict: its shell reads files"), r.err());
                if (verb.equals("ask")) assertTrue(r.err().contains("<id>: accepted|rejected|superseded|fix|defer|reject - <reason>"), r.err());
                if (verb.equals("transfer")) assertTrue(r.err().contains("  xr transfer adopt "), r.err());
            }
        }
        assertTrue(FrictionLog.of(StateLog.in(xr.state())).read().occurrences().isEmpty());
    }

    @Test
    void helpTakesPrecedenceOverOtherArguments() throws Exception {
        var xr = new XrProcess(home);
        for (var args : List.of(new String[]{"impl", "--profile", "x", "-h"}, new String[]{"plan", "--model", "m", "--help"})) {
            var r = xr.run(args);
            assertEquals(0, r.exit(), r.err());
            assertTrue(r.err().startsWith("  xr " + args[0] + " "), r.err());
        }
        assertTrue(FrictionLog.of(StateLog.in(xr.state())).read().occurrences().isEmpty());
    }

    @Test
    void helpTokensAsFlagValuesAreData() throws Exception {
        var xr = new XrProcess(home);
        for (var detail : List.of("-h", "--help")) {
            var r = xr.run("friction", "add", "--kind", "cli-usage", "--detail", detail);
            assertEquals(0, r.exit(), r.err());
            assertTrue(r.out().startsWith("recorded "), r.out());
            assertFalse(r.err().contains("  xr friction "), r.err());
        }
        assertEquals(List.of("-h", "--help"), FrictionLog.of(StateLog.in(xr.state())).read().occurrences().stream().map(o -> o.detail()).toList());
    }

    @Test
    void anUnknownHelpVerbIsAUsageError() throws Exception {
        var xr = new XrProcess(home);
        var r = xr.run("help", "nonsense");
        assertEquals(2, r.exit(), r.err());
        assertTrue(r.err().contains("unknown command: nonsense"), r.err());
        assertEquals(1, FrictionLog.of(StateLog.in(xr.state())).read().occurrences().size());
    }
}
