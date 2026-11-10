package xr.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.state.TurnStatus;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// `xr wait` through an in-memory user manager: settled targets return at once, `--any` and `--all` take their exit codes in argument order, and `--timeout` exits 14.
class WaiterTest {
    @TempDir
    Path dir;

    Waiter waiter(TestState s) {
        return new Waiter(s.log, s.units, new PrintStream(new ByteArrayOutputStream()));
    }

    /// One session per status, each with its turn 1 ended so; slots for all of them.
    static Waiter.Target ended(TestState s, TurnStatus status) throws Exception {
        var r = s.start();
        s.end(r.id(), r.turn(), status);
        return new Waiter.Target(r.id(), r.turn());
    }

    @Test
    void alreadySettledTargetsReturnAtOnce() throws Exception {
        var s = new TestState(dir);
        java.nio.file.Files.writeString(s.config.resolve(Slots.FILE), "fake=9\n");
        var done = ended(s, TurnStatus.DONE);
        var started = Instant.now();
        var out = waiter(s).await(List.of(done), Waiter.For.END, false, Optional.empty(), Duration.ofMinutes(10));
        assertEquals(0, out.exit());
        assertFalse(out.timedOut());
        assertTrue(Duration.between(started, Instant.now()).toMillis() < 2000);
    }

    @Test
    void anyAndAllTakeExitCodesInArgumentOrder() throws Exception {
        var s = new TestState(dir);
        java.nio.file.Files.writeString(s.config.resolve(Slots.FILE), "fake=9\n");
        var question = ended(s, TurnStatus.QUESTION);
        var failed = ended(s, TurnStatus.FAILED);
        var done = ended(s, TurnStatus.DONE);
        var w = waiter(s);
        var stall = Duration.ofMinutes(10);
        assertEquals(10, w.await(List.of(question, failed), Waiter.For.ATTENTION, false, Optional.empty(), stall).exit());
        assertEquals(1, w.await(List.of(failed, question), Waiter.For.ATTENTION, false, Optional.empty(), stall).exit());
        assertEquals(1, w.await(List.of(done, failed, question), Waiter.For.ATTENTION, true, Optional.empty(), stall).exit());
        assertEquals(10, w.await(List.of(done, question, failed), Waiter.For.ATTENTION, true, Optional.empty(), stall).exit());
        assertEquals(0, w.await(List.of(done, done), Waiter.For.ATTENTION, true, Optional.empty(), stall).exit());
        // --any with one running target and one settled: the settled one
        var running = s.start();
        assertEquals(1, w.await(List.of(new Waiter.Target(running.id(), running.turn()), failed), Waiter.For.ATTENTION, false, Optional.empty(), stall).exit());
    }

    @Test
    void timeoutExits14EvenWithOneTargetSettled() throws Exception {
        var s = new TestState(dir);
        java.nio.file.Files.writeString(s.config.resolve(Slots.FILE), "fake=9\n");
        var done = ended(s, TurnStatus.DONE);
        var running = s.start();
        var target = new Waiter.Target(running.id(), running.turn());
        var out = waiter(s).await(List.of(done, target), Waiter.For.ATTENTION, true, Optional.of(Duration.ofSeconds(1)), Duration.ofMinutes(10));
        assertEquals(14, out.exit());
        assertTrue(out.timedOut());
        assertTrue(out.views().get(0).settled());
        assertFalse(out.views().get(1).settled());
        assertEquals("launched", out.views().get(1).turn().stateKey(), "a timeout changes no turn state");
        // --any with nothing settled times out too
        assertEquals(14, waiter(s).await(List.of(target), Waiter.For.ATTENTION, false, Optional.of(Duration.ofSeconds(1)), Duration.ofMinutes(10)).exit());
    }

    @Test
    void aTurnWhoseUnitIsGoneSettlesAsLost() throws Exception {
        var s = new TestState(dir);
        var r = s.start();
        s.units.gone(r.unit());
        var out = waiter(s).await(List.of(new Waiter.Target(r.id(), r.turn())), Waiter.For.END, false, Optional.of(Duration.ofSeconds(10)), Duration.ofMinutes(10));
        assertEquals(12, out.exit());
        assertEquals("lost", out.views().getFirst().turn().stateKey());
    }

    /// A clock the test moves: a suspend moves the wall clock and leaves the monotonic one.
    static final class TestClock implements Waiter.Clock {
        Instant wall = Instant.parse("2026-11-10T10:00:00Z");
        long mono = Duration.ofHours(50).toNanos();

        public Instant wall() {
            return wall;
        }

        public long monoNanos() {
            return mono;
        }

        void run(Duration d) {
            wall = wall.plus(d);
            mono += d.toNanos();
        }

        void suspend(Duration d) {
            wall = wall.plus(d);
        }
    }

    record Running(Waiter.Target target, Path log) {}

    /// A turn whose harness started a minute ago (`clock` now) in a unit that became active then, with no suspend since.
    static Running running(TestState s, TestClock clock) throws Exception {
        var r = s.start();
        var runDir = s.history().find(r.id()).runDir();
        var log = runDir.resolve("turn-1.jsonl");
        var started = clock.wall.minusSeconds(60);
        s.units.activations.put(r.unit(), new xr.unit.Units.Activation(started, (clock.mono - Duration.ofSeconds(60).toNanos()) / 1000));
        s.log.append(new xr.state.Event.Started(r.id(), r.turn(), started, 1, "inv", log));
        return new Running(new Waiter.Target(r.id(), r.turn()), log);
    }

    boolean stalled(Waiter w, TestState s, Waiter.Target t) throws Exception {
        var review = s.history().find(t.id());
        return w.stalled(t, review, review.latest(), Duration.ofMinutes(10));
    }

    @Test
    void aSuspendDuringTheWaitIsNotIdleTime() throws Exception {
        var s = new TestState(dir);
        var clock = new TestClock();
        var t = running(s, clock).target();
        var w = new Waiter(s.log, s.units, new PrintStream(new ByteArrayOutputStream()), clock);
        assertFalse(stalled(w, s, t));
        clock.suspend(Duration.ofHours(8));
        clock.run(Duration.ofSeconds(5));
        assertFalse(stalled(w, s, t), "eight hours of suspend are not eight hours of silence");
        clock.run(Duration.ofMinutes(8));
        assertFalse(stalled(w, s, t));
        clock.run(Duration.ofMinutes(1));
        assertTrue(stalled(w, s, t), "1m before the wait and 9m05s of running time since");
    }

    @Test
    void aSuspendBeforeTheWaitIsNotIdleTime() throws Exception {
        var s = new TestState(dir);
        var clock = new TestClock();
        var t = running(s, clock).target();
        clock.suspend(Duration.ofHours(2));
        clock.run(Duration.ofSeconds(30));
        var w = new Waiter(s.log, s.units, new PrintStream(new ByteArrayOutputStream()), clock);
        assertFalse(stalled(w, s, t), "the turn has run for 90s; the two hours of suspend since its unit started do not count");
        clock.run(Duration.ofMinutes(9));
        assertTrue(stalled(w, s, t));
    }

    @Test
    void aTurnSilentForTheWholeWindowStallsAtOnceAndProgressRestartsTheWindow() throws Exception {
        var s = new TestState(dir);
        var clock = new TestClock();
        var running = running(s, clock);
        var t = running.target();
        clock.run(Duration.ofMinutes(10));
        var w = new Waiter(s.log, s.units, new PrintStream(new ByteArrayOutputStream()), clock);
        assertTrue(stalled(w, s, t), "silent since its start 11m ago, with no suspend");
        Files.writeString(running.log(), "{\"type\":\"session\",\"id\":\"s1\"}\n");
        assertFalse(stalled(w, s, t), "the log grew");
        clock.run(Duration.ofMinutes(9));
        assertFalse(stalled(w, s, t));
        clock.run(Duration.ofMinutes(1));
        assertTrue(stalled(w, s, t));
    }

    @Test
    void targetsNameAnExistingTurn() throws Exception {
        var s = new TestState(dir);
        var r = s.start();
        var h = s.history();
        assertEquals(new Waiter.Target(r.id(), r.turn()), Waiter.Target.parse(r.id().value(), h));
        assertEquals(new Waiter.Target(r.id(), r.turn()), Waiter.Target.parse(r.id() + ":1", h));
        assertThrows(xr.cli.UserError.class, () -> Waiter.Target.parse(r.id() + ":2", h));
        assertThrows(xr.cli.UserError.class, () -> Waiter.Target.parse("nope:1", h));
    }
}
