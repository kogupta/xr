package xr.plan;

import xr.cli.UserError;

import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/// The outcome check: did a commit after a verdict change the lines an accepted finding cites? A change within [EvidenceCheck#SLACK] lines of a cited range counts as the finding acted on, which `xr calib` counts as an independent accept. No change says nothing, so the check never rejects.
///
/// It reads git only (`rev-parse`, `rev-list`, `diff`). The diff runs from the last commit at or before the verdict to HEAD, so its old side has the line numbers the reviewer saw; uncommitted changes do not count.
public final class Outcome {
    private Outcome() {}

    /// An accepted finding to check: its review's project, the verdict time and the evidence text with its `path:line` citations.
    public record Candidate(Calibration.FindingKey key, Path project, Instant since, String evidence) {}

    static final Pattern HUNK = Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+\\d+(?:,\\d+)? @@", Pattern.MULTILINE);

    /// The git top-level of `dir`, or empty when it is not in a git work tree.
    public static Optional<Path> topLevel(Path dir) throws IOException, InterruptedException {
        var r = git(dir, "rev-parse", "--show-toplevel");
        return r.exit() == 0 && !r.out().isBlank() ? Optional.of(Path.of(r.out().strip())) : Optional.empty();
    }

    /// The candidates in `repo` whose cited lines a later commit changed. Candidates whose project is outside `repo`, or that cite no file in it, are skipped.
    public static Set<Calibration.FindingKey> changed(List<Candidate> candidates, Path repo) throws IOException, InterruptedException {
        var top = topLevel(repo).orElseThrow(() -> new UserError("--outcome needs a git work tree: " + repo));
        var out = new HashSet<Calibration.FindingKey>();
        var bases = new HashMap<Instant, Optional<String>>();
        var diffs = new HashMap<String, List<int[]>>();
        for (var c : candidates) {
            var project = real(c.project());
            if (!project.startsWith(top)) continue;
            var base = bases.get(c.since());
            if (base == null) {
                var r = git(top, "rev-list", "-1", "--before=" + c.since().truncatedTo(ChronoUnit.SECONDS), "HEAD");
                base = r.exit() == 0 && !r.out().isBlank() ? Optional.of(r.out().strip()) : Optional.empty();
                bases.put(c.since(), base);
            }
            if (base.isEmpty()) continue;
            for (var ref : EvidenceCheck.refs(c.evidence(), project)) {
                if (!ref.file().startsWith(top)) continue;
                var rel = top.relativize(ref.file()).toString();
                var key = base.get() + " " + rel;
                var ranges = diffs.get(key);
                if (ranges == null) {
                    var r = git(top, "diff", "-U0", "--no-color", "--no-ext-diff", base.get(), "HEAD", "--", rel);
                    ranges = r.exit() == 0 ? oldRanges(r.out()) : List.of();
                    diffs.put(key, ranges);
                }
                if (touches(ranges, ref.from(), Math.max(ref.from(), ref.to()))) {
                    out.add(c.key());
                    break;
                }
            }
        }
        return out;
    }

    /// The old-side line ranges of a `-U0` diff, as {first, last}. A pure insertion after line a is {a, a + 1}: it sits between those two lines.
    static List<int[]> oldRanges(String diff) {
        var out = new ArrayList<int[]>();
        var m = HUNK.matcher(diff);
        while (m.find()) {
            var start = Integer.parseInt(m.group(1));
            var count = m.group(2) == null ? 1 : Integer.parseInt(m.group(2));
            out.add(count == 0 ? new int[]{start, start + 1} : new int[]{start, start + count - 1});
        }
        return out;
    }

    static boolean touches(List<int[]> ranges, int from, int to) {
        var lo = from - EvidenceCheck.SLACK;
        var hi = to + EvidenceCheck.SLACK;
        return ranges.stream().anyMatch(r -> r[0] <= hi && r[1] >= lo);
    }

    /// The real path when it exists, so a symlinked project still lies under git's top-level.
    private static Path real(Path p) throws IOException {
        return java.nio.file.Files.exists(p) ? p.toRealPath() : p.toAbsolutePath().normalize();
    }

    record Run(int exit, String out) {}

    private static Run git(Path dir, String... args) throws IOException, InterruptedException {
        var cmd = new ArrayList<>(List.of("git", "-C", dir.toString()));
        cmd.addAll(List.of(args));
        var p = new ProcessBuilder(cmd).redirectError(Redirect.DISCARD).redirectInput(Redirect.from(Path.of("/dev/null").toFile())).start();
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(1, TimeUnit.MINUTES)) {
            p.destroyForcibly();
            throw new UserError("`" + String.join(" ", cmd) + "` did not finish within 1m");
        }
        return new Run(p.exitValue(), out);
    }
}
