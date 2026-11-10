package xr.state;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// The event log's one lock and its complete records: concurrent appends from two JVMs, torn lines and torn batches.
class StateLogTest {
    @Test
    void twoJvmsAppendingAThousandEventsEachLeaveTwoThousandParseableLines(@TempDir Path state) throws Exception {
        var javaCmd = ProcessHandle.current().info().command().orElse("java");
        var cp = Path.of(AppendWorker.class.getProtectionDomain().getCodeSource().getLocation().toURI()) + java.io.File.pathSeparator
                + Path.of(StateLog.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var workers = new ArrayList<Process>();
        for (var id : List.of("w1", "w2")) {
            workers.add(new ProcessBuilder(javaCmd, "-cp", cp, AppendWorker.class.getName(), state.toString(), id, "1000").inheritIO().start());
        }
        for (var w : workers) assertEquals(0, w.waitFor());
        var lines = Files.readAllLines(state.resolve("reviews.jsonl"));
        assertEquals(2000, lines.size());
        var history = StateLog.in(state).read();
        assertEquals(List.of(), history.skipped());
        assertEquals(2000, history.events().size());
        assertEquals(1000, history.events().stream().filter(e -> e.id().value().equals("w1")).count());
    }

    @Test
    void aTornLineFollowedByAnAppendKeepsTheNewEventAndSkipsOneLine(@TempDir Path state) throws Exception {
        var log = StateLog.in(state);
        Files.writeString(log.file(), HistoryTest.START_1 + "\n" + HistoryTest.END_1.substring(0, 30));
        // the unterminated last line may be a write in progress: no warning, no skip
        assertEquals(List.of(), log.readQuietly().skipped());
        assertEquals(Optional.empty(), log.warning(log.readQuietly()));
        assertEquals(1, log.readQuietly().events().size());

        log.append(EventCodec.parse(HistoryTest.END_1));
        var lines = Files.readAllLines(log.file());
        assertEquals(3, lines.size(), "the torn record stays on its own line");
        var history = log.readQuietly();
        assertEquals(List.of(2), history.skipped().stream().map(History.Skipped::line).toList());
        assertEquals(2, history.events().size());
        assertInstanceOf(Event.End.class, history.events().getLast());
    }

    @Test
    void aRecordTornInsideAMultiByteCharacterIsIgnoredThenSkipped(@TempDir Path state) throws Exception {
        var log = StateLog.in(state);
        log.append(EventCodec.parse(HistoryTest.START_1));
        // the first two bytes of a three-byte character (U+2014), as a crash leaves them
        var torn = HistoryTest.END_1.replace("\"exit\":0", "\"title\":\"a").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (var out = Files.newOutputStream(log.file(), java.nio.file.StandardOpenOption.APPEND)) {
            out.write(torn, 0, 40);
            out.write(new byte[] {(byte) 0xE2, (byte) 0x80});
        }
        assertEquals(1, log.readQuietly().events().size(), "an unterminated tail is left out");
        assertEquals(List.of(), log.readQuietly().skipped());

        log.append(EventCodec.parse(HistoryTest.END_1));
        var history = log.read();
        assertEquals(List.of(2), history.skipped().stream().map(History.Skipped::line).toList(), "the terminated torn record is one skipped line");
        assertEquals(2, history.events().size());
        assertInstanceOf(Event.End.class, history.events().getLast());
        // and later decisions still go through
        log.append(EventCodec.parse(HistoryTest.START_2));
        assertEquals(3, log.readQuietly().events().size());
    }

    @Test
    void aDecisionOfSeveralEventsIsOneBatchLine(@TempDir Path state) throws Exception {
        var log = StateLog.in(state);
        log.append(EventCodec.parse(HistoryTest.START_1));
        var verdictAndEnd = List.of(EventCodec.parse(HistoryTest.VERDICT_1), EventCodec.parse(HistoryTest.END_1));
        log.transaction(tx -> {
            tx.append(verdictAndEnd);
            return null;
        });
        var lines = Files.readAllLines(log.file());
        assertEquals(2, lines.size());
        assertTrue(lines.getLast().startsWith("{\"ev\":\"batch\",\"events\":[{\"ev\":\"verdict\""), lines.getLast());
        assertEquals(verdictAndEnd, log.read().events().subList(1, 3));
    }

    @Test
    void aTornBatchContributesNoneOfItsEvents(@TempDir Path state) throws Exception {
        var log = StateLog.in(state);
        log.append(EventCodec.parse(HistoryTest.START_1));
        var batch = EventCodec.renderLine(List.of(EventCodec.parse(HistoryTest.VERDICT_1), EventCodec.parse(HistoryTest.END_1)));
        // a crash cut the verdict-and-end decision short; the next decision terminates it
        Files.writeString(log.file(), batch.substring(0, batch.length() - 20), java.nio.file.StandardOpenOption.APPEND);
        log.append(EventCodec.parse(HistoryTest.START_2.replace("\"r1\"", "\"r2\"").replace("\"turn\":2", "\"turn\":1")
                .replace("\"ide\":\"off\",", "\"ide\":\"off\",\"model\":\"m\",\"project\":\"/p\",\"title\":\"t\",\"runDir\":\"/r2\",\"kind\":\"review\",\"harness\":\"codex\",")));
        var history = log.readQuietly();
        assertEquals(1, history.skipped().size());
        assertEquals(List.of(), history.verdicts(ReviewId.of("r1")), "no verdict from the torn batch");
        var turn = history.find(Optional.of("r1")).turns().getFirst();
        assertEquals(Optional.empty(), turn.end(), "the turn stays unended");
    }

    @Test
    void aNestedTransactionJoinsTheOuterOne(@TempDir Path state) throws Exception {
        var log = StateLog.in(state);
        log.transaction(outer -> {
            log.append(EventCodec.parse(HistoryTest.START_1));
            assertEquals(1, outer.history().events().size());
            return null;
        });
    }
}
