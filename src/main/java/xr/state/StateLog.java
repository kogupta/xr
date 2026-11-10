package xr.state;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/// The event log file, `reviews.jsonl` in the state directory, and the one lock that guards decisions over it.
///
/// Every decision that reads state and appends events runs as a [#transaction]: take the lock, read the log, decide, write the decision as one line, `force`, release. A decision with one event is that event's line; a decision with several is one `{"ev":"batch","events":[...]}` line (see [EventCodec#renderLine]). A line is the unit of atomicity, so a decision is either fully in the log or not at all. Reads that decide nothing ([#read]) take no lock.
///
/// The lock is `FileChannel.lock()` on `state.lock` next to the log: on Linux a POSIX record lock (`fcntl F_SETLKW`), which the kernel releases when the process dies. POSIX locks belong to the process and closing any descriptor of the file drops them, so each JVM opens `state.lock` once and serialises its own threads with one [ReentrantLock] around it.
public record StateLog(Path file) {
    private static final ReentrantLock HOLDER = new ReentrantLock();
    private static final Map<Path, FileChannel> LOCK_FILES = new ConcurrentHashMap<>();

    public static StateLog in(Path stateDir) {
        return new StateLog(stateDir.resolve("reviews.jsonl"));
    }

    /// The work done under the lock.
    @FunctionalInterface
    public interface Body<T> {
        T run(Tx tx) throws IOException, InterruptedException;
    }

    /// The open transaction: the history as read under the lock, and the appends that record the decision.
    public final class Tx {
        /// The log as it is under the lock, read again on each call, so it includes what this transaction (or one nested in it) appended.
        public History history() throws IOException {
            return History.read(lines());
        }

        /// One decision: one line, written with one append and forced to disk. Nothing to append is a no-op.
        public void append(List<? extends Event> events) throws IOException {
            if (events.isEmpty()) return;
            write(EventCodec.renderLine(List.copyOf(events)));
        }

        public void append(Event event) throws IOException {
            append(List.of(event));
        }

        /// One line appended to another log of the state directory (`friction.jsonl`), under the same lock and with the same torn-write handling.
        public void appendLine(Path other, String line) throws IOException {
            write(other, line);
        }
    }

    /// Runs `body` holding the state lock. A nested transaction in the same thread joins the outer one.
    public <T> T transaction(Body<T> body) throws IOException, InterruptedException {
        HOLDER.lock();
        try {
            if (HOLDER.getHoldCount() > 1) return body.run(new Tx());
            Files.createDirectories(file.getParent());
            var channel = LOCK_FILES.computeIfAbsent(file.getParent().resolve("state.lock").toAbsolutePath().normalize(), StateLog::openLockFile);
            try (var lock = channel.lock()) {
                return body.run(new Tx());
            }
        } finally {
            HOLDER.unlock();
        }
    }

    private static FileChannel openLockFile(Path path) {
        try {
            return FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /// One event as its own decision.
    public void append(Event event) throws IOException {
        try {
            transaction(tx -> {
                tx.append(event);
                return null;
            });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for the state lock", e);
        }
    }

    /// Appends `line` and a newline. When the file does not end with a newline (a record cut short by a crash), a newline goes first, so the torn record stays one skipped line and this one starts on its own.
    private void write(String line) throws IOException {
        write(file, line);
    }

    private static void write(Path file, String line) throws IOException {
        if (!HOLDER.isHeldByCurrentThread()) throw new IllegalStateException("an append outside a transaction");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            var size = ch.size();
            var torn = false;
            if (size > 0) {
                var last = ByteBuffer.allocate(1);
                ch.read(last, size - 1);
                torn = last.get(0) != '\n';
            }
            var bytes = ((torn ? "\n" : "") + line + "\n").getBytes(StandardCharsets.UTF_8);
            var buf = ByteBuffer.wrap(bytes);
            var at = size;
            while (buf.hasRemaining()) at += ch.write(buf, at);
            ch.force(false);
        }
    }

    /// The complete lines of the log, split at newline bytes before decoding, so a record cut inside a multi-byte character cannot fail the whole read. An unterminated last line is left out without a warning: it may be a write in progress, and a torn one is terminated by the next append. A complete line that is not valid UTF-8 (a torn record terminated so) becomes [#UNREADABLE], which [History#read] skips with a warning like any other unparseable line.
    List<String> lines() throws IOException {
        return completeLines(file);
    }

    /// The complete lines of any log of the state directory, read as [#lines] reads the event log.
    public static List<String> completeLines(Path file) throws IOException {
        if (!Files.exists(file)) return List.of();
        var bytes = Files.readAllBytes(file);
        var lines = new ArrayList<String>();
        var from = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] != '\n') continue;
            lines.add(decode(bytes, from, i));
            from = i + 1;
        }
        return lines;
    }

    /// What a complete line that is not valid UTF-8 reads as: not JSON, so it is skipped and counted.
    static final String UNREADABLE = "(not valid UTF-8)";

    private static String decode(byte[] bytes, int from, int to) {
        var end = to > from && bytes[to - 1] == '\r' ? to - 1 : to;
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, from, end - from)).toString();
        } catch (CharacterCodingException e) {
            return UNREADABLE;
        }
    }

    /// The history, with one warning on stderr when lines were skipped.
    public History read() throws IOException {
        var history = History.read(lines());
        warning(history).ifPresent(System.err::println);
        return history;
    }

    /// The history without the warning, for repeated reads (`xr wait`).
    public History readQuietly() throws IOException {
        return History.read(lines());
    }

    /// `xr: skipped N line(s) of <file>: line L (reason), ...`, naming the first three.
    public Optional<String> warning(History history) {
        var skipped = history.skipped();
        if (skipped.isEmpty()) return Optional.empty();
        var named = skipped.stream().limit(3).map(s -> "line " + s.line() + " (" + s.reason() + ")").collect(Collectors.joining(", "));
        return Optional.of("xr: skipped " + skipped.size() + " unreadable line(s) of " + file + ": " + named + (skipped.size() > 3 ? ", ..." : ""));
    }
}
