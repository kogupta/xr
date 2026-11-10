package xr.chore;

import xr.cli.UserError;
import xr.json.Json;
import xr.markdown.Markdown;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static xr.process.Processes.exec;

/// A chore brief's machine-checked parts: the files it may change (`## Files`, one path or glob per bullet, relative to the project) and the command that proves it done (`## Acceptance`, the first fenced block).
public record Chore(List<String> files, String acceptance) {

    public static Chore parse(String brief) {
        var files = Markdown.section(brief, "files").stream()
                .flatMap(s -> s.lines().stream())
                .filter(l -> l.strip().startsWith("- "))
                .map(l -> l.strip().substring(2).strip().replace("`", ""))
                .toList();
        var acceptance = Markdown.section(brief, "acceptance").flatMap(Markdown.Section::firstFence).orElse(null);
        if (files.isEmpty()) {
            throw new UserError("the brief needs a \"## Files\" section listing, one per \"- \" bullet, every path or glob the chore may change");
        }
        if (acceptance == null || acceptance.isBlank()) {
            throw new UserError("the brief needs a \"## Acceptance\" section with a fenced shell block that exits 0 when the chore is done");
        }
        for (var f : files) {
            if (f.startsWith("/") || f.contains("..")) throw new UserError("Files entries are project-relative: " + f);
        }
        return new Chore(List.copyOf(files), acceptance);
    }

    boolean allows(String path) {
        var p = Path.of(path);
        return files.stream().anyMatch(g -> g.equals(path)
                || java.nio.file.FileSystems.getDefault().getPathMatcher("glob:" + g).matches(p));
    }

    /// The tree before the chore: HEAD, branch, and a content hash of every path git reports as changed, so a chore that starts on a dirty tree (an uncommitted brief, say) is judged only by what it changed itself.
    public record Baseline(String head, String branch, Map<String, String> dirty) {
        public static Baseline capture(Path project) throws IOException, InterruptedException {
            var head = git(project, "rev-parse", "HEAD");
            if (head.startsWith("fatal")) throw new UserError(project + " is not a git repository with a commit");
            return new Baseline(head, git(project, "rev-parse", "--abbrev-ref", "HEAD"), dirtyHashes(project));
        }

        public void save(Path runDir) throws IOException {
            Files.writeString(runDir.resolve("baseline.json"),
                    Json.write(Map.of("head", head, "branch", branch, "dirty", dirty)));
        }

        static Baseline load(Path runDir) throws IOException {
            var o = (Json.Obj) Json.parse(Files.readString(runDir.resolve("baseline.json")));
            var dirty = new LinkedHashMap<String, String>();
            ((Json.Obj) o.get("dirty")).fields().forEach((k, v) -> dirty.put(k, ((Json.Str) v).value()));
            return new Baseline(o.str("head"), o.str("branch"), dirty);
        }
    }

    public record Verdict(boolean passed, String report) {}

    /// HEAD and branch unchanged, nothing outside `## Files` changed since the baseline, and the acceptance command exits 0 within [#ACCEPTANCE_TIMEOUT]. Its output goes to `turn-N-acceptance.log`.
    public static Verdict verify(Path project, Path runDir, int n) throws IOException, InterruptedException {
        var spec = parse(Files.readString(runDir.resolve("brief.md")));
        var base = Baseline.load(runDir);
        var lines = new ArrayList<String>();
        var ok = true;

        var head = git(project, "rev-parse", "HEAD");
        var branch = git(project, "rev-parse", "--abbrev-ref", "HEAD");
        if (!head.equals(base.head()) || !branch.equals(base.branch())) {
            ok = false;
            lines.add("FAIL head/branch moved: " + base.branch() + "@" + abbrev(base.head()) + " -> " + branch + "@" + abbrev(head));
        } else {
            lines.add("ok   head/branch unchanged: " + branch + "@" + abbrev(head));
        }

        var now = dirtyHashes(project);
        var changed = new java.util.TreeSet<String>();
        now.forEach((p, h) -> {
            if (!h.equals(base.dirty().get(p))) changed.add(p);
        });
        base.dirty().keySet().stream().filter(p -> !now.containsKey(p)).forEach(changed::add); // reverted to HEAD
        var outside = changed.stream().filter(p -> !spec.allows(p)).toList();
        if (!outside.isEmpty()) {
            ok = false;
            lines.add("FAIL changed outside Files: " + String.join(", ", outside));
        }
        lines.add((outside.isEmpty() ? "ok   " : "     ") + "changed " + changed.size() + " file(s)"
                + (changed.isEmpty() ? "" : ": " + String.join(", ", changed)));

        var accLog = runDir.resolve("turn-" + n + "-acceptance.log");
        var proc = new ProcessBuilder("bash", "-c", spec.acceptance()).directory(project.toFile())
                .redirectErrorStream(true).redirectOutput(accLog.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile())).start();
        String acc;
        if (!proc.waitFor(ACCEPTANCE_TIMEOUT.toSeconds(), java.util.concurrent.TimeUnit.SECONDS)) {
            proc.descendants().forEach(ProcessHandle::destroyForcibly);
            proc.destroyForcibly();
            ok = false;
            acc = "FAIL acceptance timed out after " + ACCEPTANCE_TIMEOUT.toSeconds() + "s";
        } else if (proc.exitValue() != 0) {
            ok = false;
            acc = "FAIL acceptance exit " + proc.exitValue();
        } else {
            acc = "ok   acceptance exit 0";
        }
        var out = Files.readAllLines(accLog);
        lines.add(acc + "  (" + accLog + ")");
        out.subList(Math.max(0, out.size() - 15), out.size()).forEach(l -> lines.add("     | " + l));

        lines.addFirst("verify: " + (ok ? "PASSED" : "FAILED"));
        return new Verdict(ok, String.join("\n", lines));
    }

    /// Every path `git status` reports (untracked included), with a hash of its content or "deleted".
    static Map<String, String> dirtyHashes(Path project) throws IOException, InterruptedException {
        var p = new ProcessBuilder("git", "status", "--porcelain=v1", "-z", "--untracked-files=all")
                .directory(project.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        var raw = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        var paths = new ArrayList<String>();
        var entries = raw.split("\0");
        for (int i = 0; i < entries.length; i++) {
            var e = entries[i];
            if (e.length() < 4) continue;
            paths.add(e.substring(3));
            if (e.charAt(0) == 'R' || e.charAt(0) == 'C') paths.add(entries[++i]); // the rename's source follows
        }
        var out = new java.util.TreeMap<String, String>();
        for (var path : paths) {
            var file = project.resolve(path);
            out.put(path, Files.isRegularFile(file) ? sha256(Files.readAllBytes(file)) : "deleted");
        }
        return out;
    }

    public static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String git(Path project, String... args) throws IOException, InterruptedException {
        var cmd = new ArrayList<>(List.of("git", "-C", project.toString()));
        cmd.addAll(List.of(args));
        return exec(cmd).strip();
    }

    static String abbrev(String sha) {
        return sha.length() > 10 ? sha.substring(0, 10) : sha;
    }

    /// How long the acceptance command may run. XR_ACCEPTANCE_TIMEOUT_S (tests) replaces it.
    public static final Duration ACCEPTANCE_TIMEOUT = Optional.ofNullable(System.getenv("XR_ACCEPTANCE_TIMEOUT_S")).filter(s -> !s.isBlank())
            .map(s -> Duration.ofSeconds(Long.parseLong(s.strip()))).orElse(Duration.ofMinutes(10));
}
