package xr.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.cli.UserError;
import xr.state.Event;
import xr.state.TurnNo;
import xr.state.TurnStatus;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/// The launch preconditions through an in-memory user manager: one turn per session, slots per harness and idempotency keys.
class LauncherTest {
    @TempDir
    Path dir;

    /// Runs the tasks at the same moment and returns what each returned or threw.
    static List<Object> race(List<Callable<?>> tasks) throws Exception {
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(tasks.size())) {
            var futures = new ArrayList<Future<?>>();
            for (var t : tasks) futures.add(pool.submit(() -> {
                go.await();
                return t.call();
            }));
            go.countDown();
            var out = new ArrayList<Object>();
            for (var f : futures) {
                try {
                    out.add(f.get());
                } catch (java.util.concurrent.ExecutionException e) {
                    out.add(e.getCause());
                }
            }
            return out;
        }
    }

    @Test
    void twoConcurrentAsksOnOneSessionLaunchOneTurn() throws Exception {
        var s = new TestState(dir);
        var first = s.start();
        s.end(first.id(), first.turn(), TurnStatus.DONE);
        var results = race(List.of(() -> s.ask(first.id()), () -> s.ask(first.id())));
        assertEquals(1, results.stream().filter(r -> r instanceof Launcher.Receipt).count(), results.toString());
        var refused = (UserError) results.stream().filter(r -> r instanceof UserError).findFirst().orElseThrow();
        assertTrue(refused.getMessage().contains("a session runs one turn at a time"), refused.getMessage());
        assertEquals(2, s.history().find(first.id()).turns().size());
        assertEquals(2, s.units.runs.size());
    }

    @Test
    void slotsPerHarness() throws Exception {
        var s = new TestState(dir);
        var a = s.start();
        var refused = assertThrows(UserError.class, s::start);
        assertTrue(refused.getMessage().contains("fake has 1 slot(s), held by " + a.id() + ":1"), refused.getMessage());

        Files.writeString(s.config.resolve(Slots.FILE), "fake=2\n");
        var b = s.start();
        assertNotEquals(a.id(), b.id());
        assertThrows(UserError.class, s::start, "two slots, both taken");

        // a lost turn frees its slot: the next launch records it and goes ahead
        s.units.gone(a.unit());
        var c = s.start();
        var h = s.history();
        assertEquals("lost", h.find(a.id()).latest().stateKey());
        assertEquals("launched", h.find(c.id()).latest().stateKey());
    }

    @Test
    void aCancellingTurnKeepsItsSlotUntilItsUnitIsGone() throws Exception {
        var s = new TestState(dir);
        var a = s.start();
        s.log.transaction(tx -> {
            tx.append(new Event.Cancel(a.id(), a.turn(), Instant.now()));
            return null;
        });
        assertThrows(UserError.class, s::start, "cancelling still holds the slot");
        s.units.gone(a.unit());
        s.start();
        assertEquals("cancelled", s.history().find(a.id()).latest().stateKey());
    }

    @Test
    void sameIdempotencyKeyLaunchesOnceAndReplaysTheReceipt() throws Exception {
        var s = new TestState(dir);
        var idem = Optional.of(new Event.Idem("k1", "a".repeat(64)));
        var results = race(List.of(() -> s.launcher.launch(s.startRequest(idem)).orElseThrow(), () -> s.launcher.launch(s.startRequest(idem)).orElseThrow()));
        var receipts = results.stream().map(r -> (Launcher.Receipt) r).toList();
        assertEquals(receipts.get(0).unit(), receipts.get(1).unit());
        assertEquals(1, receipts.stream().filter(Launcher.Receipt::replayed).count());
        assertEquals(1, s.units.runs.size(), "one unit");
        assertEquals(1, s.history().reviews().size());

        var other = Optional.of(new Event.Idem("k1", "b".repeat(64)));
        var e = assertThrows(UserError.class, () -> s.launcher.launch(s.startRequest(other)));
        assertTrue(e.getMessage().contains("--idem k1 was used for a different request"), e.getMessage());
    }

    @Test
    void aReplayedReplyAfterItsTurnLaunchedReturnsTheReceipt() throws Exception {
        var s = new TestState(dir);
        var first = s.start();
        s.end(first.id(), first.turn(), TurnStatus.QUESTION);
        var idem = Optional.of(new Event.Idem("reply-1", "c".repeat(64)));
        var answer = new Event.Answer(first.id(), first.turn(), Instant.now(), List.of(new Event.AnswerItem(new xr.envelope.Envelope.QuestionId("Q1"), "a")), idem);
        var launched = s.launcher.launch(s.askRequest(first.id(), idem, List.of(answer))).orElseThrow();
        assertFalse(launched.replayed());
        // the question is answered now, so a fresh reply would be refused; the key is checked first
        var refusing = new Launcher.Request(Optional.of(first.id()), xr.harness.HarnessName.FAKE, idem, h -> {
            throw new UserError("no open question");
        });
        var replay = s.launcher.launch(refusing).orElseThrow();
        assertTrue(replay.replayed());
        assertEquals(launched.unit(), replay.unit());
        assertEquals(new TurnNo(2), replay.turn());
        assertEquals("launched", replay.state());
    }
}
