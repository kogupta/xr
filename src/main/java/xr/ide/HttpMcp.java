package xr.ide;

import xr.session.ToolResult;
import xr.cli.UserError;
import xr.json.Json;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/// Minimal streamable-HTTP MCP client: initialize once, then tools/call. Handles JSON and SSE replies.
record HttpMcp(java.net.http.HttpClient client, java.net.URI uri, String sessionId, String label) {
    static HttpMcp connect(String url, String label, String fix) throws IOException, InterruptedException {
        var client = java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        var probe = new HttpMcp(client, java.net.URI.create(url), null, label);
        java.net.http.HttpResponse<String> resp;
        try {
            resp = probe.post("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"xr-preflight\",\"version\":\"1\"}}}");
        } catch (IOException e) {
            throw new UserError(label + " not reachable at " + url + " (" + e.getClass().getSimpleName() + "); " + fix);
        }
        if (resp.statusCode() / 100 != 2) {
            throw new UserError(label + " at " + url + " answered HTTP " + resp.statusCode() + "; " + fix);
        }
        var mcp = new HttpMcp(client, probe.uri(), resp.headers().firstValue("mcp-session-id").orElse(null), label);
        mcp.post("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        return mcp;
    }

    ToolResult call(String tool, Map<String, Object> args) throws IOException, InterruptedException {
        var body = Json.write(Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/call",
                "params", Map.of("name", tool, "arguments", args)));
        var resp = post(body);
        var reply = resp.body().lines()
                .map(l -> l.startsWith("data:") ? l.substring(5).strip() : l.strip())
                .filter(l -> l.startsWith("{"))
                .map(Json::parse)
                .filter(j -> j instanceof Json.Obj o && o.get("id") != null)
                .findFirst()
                .orElseThrow(() -> new UserError(label + " gave no reply to " + tool + " (HTTP " + resp.statusCode() + ")"));
        var obj = (Json.Obj) reply;
        if (obj.get("error") instanceof Json.Obj e) {
            throw new UserError(label + " rejected " + tool + ": " + e.str("message") + " (tool disabled in IntelliJ settings?)");
        }
        if (!(obj.get("result") instanceof Json.Obj r)) {
            throw new UserError(label + " sent a malformed reply to " + tool);
        }
        var text = r.get("content") instanceof Json.Arr(List<Json> parts)
                ? parts.stream().filter(p -> p instanceof Json.Obj).map(p -> ((Json.Obj) p).str("text"))
                .filter(java.util.Objects::nonNull).collect(Collectors.joining("\n"))
                : "";
        return new ToolResult(r.get("isError") instanceof Json.Bool(var b) && b, text);
    }

    java.net.http.HttpResponse<String> post(String body) throws IOException, InterruptedException {
        var req = java.net.http.HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body));
        if (sessionId != null) req.header("Mcp-Session-Id", sessionId);
        return client.send(req.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
    }
}
