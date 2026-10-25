package xr;

record ToolResult(boolean isError, String text) {
    Json json() {
        try {
            return Json.parse(text);
        } catch (RuntimeException e) {
            return new Json.Str(text);
        }
    }
}
