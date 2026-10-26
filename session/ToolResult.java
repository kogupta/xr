package xr.session;

import xr.json.Json;

public record ToolResult(boolean isError, String text) {
    public Json json() {
        try {
            return Json.parse(text);
        } catch (RuntimeException e) {
            return new Json.Str(text);
        }
    }
}
