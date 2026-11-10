package xr.cli;

import xr.state.TurnNo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;

/// Flag and argument values as typed: paths, durations, turn numbers and message arguments.
public final class Args {
    private Args() {}

    /// `--project`: an existing absolute directory.
    static Path projectDir(Flags f, String hint) {
        var project = Path.of(f.required("project", hint));
        if (!project.isAbsolute() || !Files.isDirectory(project)) {
            throw new UserError("--project must be an existing absolute directory: " + project);
        }
        return project;
    }

    /// `--add-dir a,b`: existing absolute directories.
    static List<Path> addDirs(String value) {
        var dirs = java.util.Arrays.stream(value.split(",")).map(Path::of).toList();
        for (var d : dirs) {
            if (!d.isAbsolute() || !Files.isDirectory(d)) {
                throw new UserError("--add-dir must be existing absolute directories: " + d);
            }
        }
        return dirs;
    }

    /// `--max-time` as omp and agy take it: a positive number with s, m or h, at most 1000h.
    static Duration maxTime(String value) {
        var m = java.util.regex.Pattern.compile("(\\d{1,9})([smh])").matcher(value);
        if (!m.matches()) throw new UserError("--max-time takes a number with s, m or h (45m, 2h): " + value);
        var n = Long.parseLong(m.group(1));
        var d = switch (m.group(2)) {
            case "s" -> Duration.ofSeconds(n);
            case "m" -> Duration.ofMinutes(n);
            default -> Duration.ofHours(n);
        };
        if (d.isZero() || d.compareTo(MAX_TIME_LIMIT) > 0) throw new UserError("--max-time must be more than 0 and at most 1000h: " + value);
        return d;
    }

    static final Duration MAX_TIME_LIMIT = Duration.ofHours(1000);

    public static TurnNo turnNumber(String value) {
        try {
            return new TurnNo(Integer.parseInt(value));
        } catch (IllegalArgumentException e) {
            throw new UserError("--turn takes a turn number: " + value);
        }
    }

    /// A message argument: `-` for stdin, `@file`, or (`fileByDefault`, a brief) a file path. A file that does not exist is a usage error naming it.
    static String readArg(String arg, boolean fileByDefault) throws IOException {
        if (arg.equals("-")) return new String(System.in.readAllBytes(), UTF_8);
        if (arg.startsWith("@")) return readFile(Path.of(arg.substring(1)));
        return fileByDefault ? readFile(Path.of(arg)) : arg;
    }

    private static String readFile(Path path) throws IOException {
        try {
            return Files.readString(path);
        } catch (java.nio.file.NoSuchFileException e) {
            throw new UserError("no such file: " + path);
        }
    }

    static String firstLine(String s) {
        var line = s.strip()
                .lines()
                .findFirst()
                .orElse("review")
                .replaceFirst("^#+\\s*", "");
        return line.length() > 80 ? line.substring(0, 80) : line;
    }
}
