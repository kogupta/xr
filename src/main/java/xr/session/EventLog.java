package xr.session;

import xr.json.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/// Reads an omp or agy turn log (codex and claude parse their own, see Harness#parse).
public final class EventLog {
    public static TurnResult read(Path log) throws IOException {
        if (!Files.exists(log)) return new TurnResult(Optional.empty(), "", List.of());
        String session = null;
        var tools = new ArrayList<String>();
        var text = "";
        var parsed = false;
        for (var line : Files.readAllLines(log)) {
            if (line.isBlank() || !line.startsWith("{")) continue;
            if (!(Json.tryParse(line).orElse(null) instanceof Json.Obj ev)) continue; // a line still being written
            parsed = true;
            // agy stream-json: init carries the conversation id, a tool step is reported ACTIVE then DONE (count the DONE), and result carries the whole final response.
            switch (Optional.ofNullable(ev.str("event")).orElse("")) {
                case "init" -> session = ev.str("conversation_id");
                case "step_update" -> {
                    if (ev.get("step_update") instanceof Json.Obj step && "tool".equals(step.str("step_type"))
                            && "DONE".equals(step.str("state"))) {
                        tools.add(agyToolLabel(step));
                    }
                }
                case "result" -> {
                    if (ev.get("result") instanceof Json.Obj r && r.str("response") != null) text = r.str("response");
                }
                default -> { }
            }
            switch (Optional.ofNullable(ev.str("type")).orElse("")) {
                case "session" -> session = ev.str("id");
                case "tool_execution_start" -> tools.add(toolLabel(ev));
                case "message_end" -> {
                    if (ev.get("message") instanceof Json.Obj msg && "assistant".equals(msg.str("role"))) {
                        var t = assistantText(msg);
                        if (!t.isBlank()) text = t;
                    }
                }
                default -> { }
            }
        }
        return new TurnResult(Optional.ofNullable(session), text, List.copyOf(tools), Optional.empty(), parsed);
    }

    /// omp invokes MCP tools as read (schema) / write (call) on xd://mcp__<server>_<tool>; label those by tool and op.
    static String toolLabel(Json.Obj ev) {
        var name = Optional.ofNullable(ev.str("toolName")).orElse("?");
        if (!(ev.get("args") instanceof Json.Obj args) || args.str("path") == null || !args.str("path").startsWith("xd://")) {
            return name;
        }
        var target = args.str("path").substring("xd://".length());
        if (!name.equals("write") || args.str("content") == null) {
            return target + " (" + name + ")";
        }
        try {
            return Json.parse(args.str("content")) instanceof Json.Obj call && call.str("op") != null
                    ? target + " op=" + call.str("op") : target;
        } catch (RuntimeException e) {
            return target;
        }
    }

    /// `run_command: <command line>`, `write_to_file: <target>`, or just the tool name.
    static String agyToolLabel(Json.Obj step) {
        var name = Optional.ofNullable(step.str("tool_name")).orElse("?");
        if (!(step.get("tool_info") instanceof Json.Obj info) || !(info.get("parameters") instanceof Json.Obj p)) return name;
        var detail = Optional.ofNullable(p.str("CommandLine")).or(() -> Optional.ofNullable(p.str("TargetFile")))
                .or(() -> Optional.ofNullable(p.str("AbsolutePath")));
        return detail.map(d -> name + ": " + (d.length() > 100 ? d.substring(0, 100) + "…" : d)).orElse(name);
    }

    static String assistantText(Json.Obj msg) {
        if (!(msg.get("content") instanceof Json.Arr(List<Json> parts))) return "";
        return parts.stream()
                .filter(p -> p instanceof Json.Obj o && "text".equals(o.str("type")))
                .map(p -> ((Json.Obj) p).str("text"))
                .collect(Collectors.joining("\n"));
    }
}
