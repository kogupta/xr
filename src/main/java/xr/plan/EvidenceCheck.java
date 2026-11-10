package xr.plan;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/// A mechanical check of a finding's evidence against the files it cites: does each `path:line` exist, and does the quoted text sit near that line. It needs no judge, so it is a label that does not come from the orchestrator (see `xr calib`). Run when the verdict is recorded; files change later.
public final class EvidenceCheck {
    private EvidenceCheck() {}

    /// `verified`: every cited line exists and every quote is found near one; `quote-mismatch`: a quote is in none of the cited windows; `bad-ref`: a cited file is missing or a line is past its end; `no-ref`: the evidence cites no `path:line`.
    public enum Result {
        VERIFIED, QUOTE_MISMATCH, BAD_REF, NO_REF;

        public String key() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }

        public static java.util.Optional<Result> of(String key) {
            return java.util.Arrays.stream(values()).filter(r -> r.key().equals(key)).findFirst();
        }
    }

    static final Pattern REF = Pattern.compile("([\\w./~-]*\\w\\.[A-Za-z0-9]{1,8}):(\\d+)(?:-(\\d+))?");
    static final Pattern QUOTE = Pattern.compile("`([^`\\n]{8,})`|\"([^\"\\n]{8,})\"");
    /// Lines around a cited range that still count as near it: reviewers cite the start of a block and quote a line inside it.
    static final int SLACK = 3;

    record Ref(Path file, int from, int to) {}

    public static Result check(String evidence, Path project) {
        var refs = refs(evidence, project);
        if (refs.isEmpty()) return Result.NO_REF;
        var windows = new ArrayList<String>();
        for (var r : refs) {
            List<String> lines;
            try {
                if (!Files.isRegularFile(r.file())) return Result.BAD_REF;
                lines = Files.readAllLines(r.file());
            } catch (IOException | java.io.UncheckedIOException e) {
                return Result.BAD_REF;
            }
            if (r.from() < 1 || r.from() > lines.size()) return Result.BAD_REF;
            var from = Math.max(1, r.from() - SLACK);
            var to = Math.min(lines.size(), Math.max(r.from(), r.to()) + SLACK);
            windows.add(normalize(String.join("\n", lines.subList(from - 1, to))));
        }
        for (var q : quotes(evidence)) {
            var want = normalize(q.endsWith("...") ? q.substring(0, q.length() - 3) : q);
            if (want.length() >= 8 && windows.stream().noneMatch(w -> w.contains(want))) return Result.QUOTE_MISMATCH;
        }
        return Result.VERIFIED;
    }

    static List<Ref> refs(String evidence, Path project) {
        var out = new ArrayList<Ref>();
        var m = REF.matcher(evidence);
        while (m.find()) {
            var name = m.group(1);
            var path = name.startsWith("/") ? Path.of(name) : name.startsWith("~/") ? Path.of(System.getProperty("user.home"), name.substring(2)) : project.resolve(name);
            var from = Integer.parseInt(m.group(2));
            out.add(new Ref(path.normalize(), from, m.group(3) == null ? from : Integer.parseInt(m.group(3))));
        }
        return out;
    }

    static List<String> quotes(String evidence) {
        var out = new ArrayList<String>();
        var m = QUOTE.matcher(evidence);
        while (m.find()) {
            var q = m.group(1) != null ? m.group(1) : m.group(2);
            if (!REF.matcher(q).matches()) out.add(q);
        }
        return out;
    }

    private static String normalize(String s) {
        return s.replaceAll("\\s+", " ").strip();
    }
}
