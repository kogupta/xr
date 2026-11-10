package xr.harness;

import xr.json.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/// The worker of the [Fake] harness: `FakeWorker <script.json> <turn> [--resume <session>]`. The script is `{"turns": [...]}` with one entry per turn:
///
/// - `session`: the session id it reports first (absent: none, as a harness that died before it started)
/// - `delay`, `silence`: milliseconds to sleep before and after the `lines`
/// - `lines`: raw stdout lines
/// - `write`: `{"relative path": "content"}`, files to write under the working directory (a chore's edits)
/// - `final`: the envelope object, written as a fenced json block, or `finalText`: the raw final text
/// - `exit`: the exit code (default 0)
/// - `die`: `supervisor-before-final` or `supervisor-after-final`, SIGKILL the parent `xr run-turn` before or after writing the final answer
///
/// It exits 1 when `--resume` does not match the entry's session, which checks the resume plumbing.
public final class FakeWorker {
    public static void main(String[] args) throws Exception {
        var script = (Json.Obj) Json.parse(Files.readString(Path.of(args[0])));
        var n = Integer.parseInt(args[1]);
        var resume = args.length > 3 && args[2].equals("--resume") ? args[3] : null;
        var turns = ((Json.Arr) script.get("turns")).items();
        if (n > turns.size()) {
            System.err.println("fake: the script has no turn " + n);
            System.exit(3);
        }
        var entry = (Json.Obj) turns.get(n - 1);
        var session = entry.str("session");
        if (resume != null && !resume.equals(session)) {
            System.err.println("fake: --resume " + resume + " does not match the scripted session " + session);
            System.exit(1);
        }
        var out = System.out;
        if (session != null) out.println(Json.write(java.util.Map.of("type", "session", "id", session)));
        out.flush();
        Thread.sleep((long) entry.num("delay"));
        if (entry.get("lines") instanceof Json.Arr(List<Json> lines)) {
            for (var l : lines) out.println(((Json.Str) l).value());
        }
        out.flush();
        if (entry.get("write") instanceof Json.Obj(var files)) {
            for (var f : files.entrySet()) Files.writeString(Path.of(f.getKey()), ((Json.Str) f.getValue()).value());
        }
        Thread.sleep((long) entry.num("silence"));
        var die = entry.str("die");
        if ("supervisor-before-final".equals(die)) killParent();
        String text = entry.get("final") instanceof Json.Obj f ? "Done.\n\n```json\n" + Json.render(f) + "\n```" : entry.str("finalText");
        if (text != null) {
            var message = java.util.Map.of("role", "assistant", "content", List.of(java.util.Map.of("type", "text", "text", text)));
            out.println(Json.write(java.util.Map.of("type", "message_end", "message", message)));
            out.flush();
        }
        if ("supervisor-after-final".equals(die)) killParent();
        System.exit((int) entry.num("exit"));
    }

    /// SIGKILL the supervisor, then wait for systemd to stop what is left of the unit.
    static void killParent() throws InterruptedException {
        ProcessHandle.current().parent().ifPresent(ProcessHandle::destroyForcibly);
        Thread.sleep(60_000);
        System.exit(9);
    }
}
