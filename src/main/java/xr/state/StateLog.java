package xr.state;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.stream.Collectors;

/// The event log file, `reviews.jsonl` in the state directory. Appends go through [EventCodec#render]; reads go through [History#read] and warn once about skipped lines.
public record StateLog(Path file) {
    private static final Object APPEND = new Object();

    public static StateLog in(Path stateDir) {
        return new StateLog(stateDir.resolve("reviews.jsonl"));
    }

    public void append(Event event) throws IOException {
        var line = EventCodec.render(event) + "\n";
        synchronized (APPEND) {
            Files.createDirectories(file.getParent());
            Files.writeString(file, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    /// The history, with one warning on stderr when lines were skipped.
    public History read() throws IOException {
        var history = Files.exists(file) ? History.read(Files.readAllLines(file)) : History.read(List.of());
        warning(history).ifPresent(System.err::println);
        return history;
    }

    /// `xr: skipped N line(s) of <file>: line L (reason), ...`, naming the first three.
    public java.util.Optional<String> warning(History history) {
        var skipped = history.skipped();
        if (skipped.isEmpty()) return java.util.Optional.empty();
        var named = skipped.stream().limit(3).map(s -> "line " + s.line() + " (" + s.reason() + ")").collect(Collectors.joining(", "));
        return java.util.Optional.of("xr: skipped " + skipped.size() + " unreadable line(s) of " + file + ": " + named + (skipped.size() > 3 ? ", ..." : ""));
    }
}
