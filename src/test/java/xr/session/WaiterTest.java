package xr.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.state.TurnStatus;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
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
