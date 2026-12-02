package xr.decide;

import xr.json.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/// Opt-in, fail-open HTTP client for the local System One decision server (`POST /v1/systemone`).
/// Enforces a total wall-clock deadline (headers + body), bounded response size (64 KiB), and strict RFC 8259 `[0,1]` validation.
public final class SystemOne {
    public static final String DEFAULT_URL = "http://127.0.0.1:54155/v1/systemone";
    public static final double IDE_SKIP_THRESHOLD = 0.40;
    static final int MAX_BODY_BYTES = 65536;
    static final int MAX_BRIEF_CHARS = 4000;
    static final Duration TIMEOUT = Duration.ofMillis(1500);

    /// Strict RFC 8259 JSON validator: validates all string escapes (rejecting `\q` and unescaped control chars) and all numeric literals outside strings (rejecting `+0.1`, `.1`, `01`).
    private static final Pattern RFC8259_NUMBER =
            Pattern.compile("^-?(?:0|[1-9]\\d*)(?:\\.\\d+)?(?:[eE][+-]?\\d+)?$");

    static boolean isStrictRfc8259Json(String json) {
        int i = 0, len = json.length();
        while (i < len) {
            char c = json.charAt(i);
            if (c == '"') {
                i++;
                boolean closed = false;
                while (i < len) {
                    char sc = json.charAt(i++);
                    if (sc < 0x20) return false;
                    if (sc == '\\') {
                        if (i >= len) return false;
                        char esc = json.charAt(i++);
                        switch (esc) {
                            case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> {}
                            case 'u' -> {
                                if (i + 4 > len) return false;
                                for (int k = 0; k < 4; k++) {
                                    char h = json.charAt(i++);
                                    boolean hex = (h >= '0' && h <= '9') || (h >= 'a' && h <= 'f') || (h >= 'A' && h <= 'F');
                                    if (!hex) return false;
                                }
                            }
                            default -> { return false; }
                        }
                    } else if (sc == '"') {
                        closed = true;
                        break;
                    }
                }
                if (!closed) return false;
                continue;
            }
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r'
                    || c == '{' || c == '}' || c == '[' || c == ']' || c == ':' || c == ',') {
                i++;
                continue;
            }
            if (c == 't' && json.startsWith("true", i)) { i += 4; continue; }
            if (c == 'f' && json.startsWith("false", i)) { i += 5; continue; }
            if (c == 'n' && json.startsWith("null", i)) { i += 4; continue; }
            if (c == '+' || c == '.' || c == '-' || (c >= '0' && c <= '9')) {
                int start = i;
                while (i < len) {
                    char nc = json.charAt(i);
                    if (nc == ',' || nc == '}' || nc == ']' || nc == ' ' || nc == '\t' || nc == '\n' || nc == '\r') break;
                    i++;
                }
                var token = json.substring(start, i);
                if (!RFC8259_NUMBER.matcher(token).matches()) return false;
                continue;
            }
            // Reject any non-RFC-8259 whitespace (e.g. \f, \v, NBSP) or unexpected character outside strings
            return false;
        }
        return true;
    }

    private static final String NEEDS_IDE_INSTRUCTIONS =
            "Does this request require IDE semantic code navigation, type resolution, compiler diagnostics, refactoring, or IDE test execution in the project?";

    public record Decision(double yesProb, long latencyMs) {}

    private SystemOne() {}

    /// Opt-in by default (C4 calibration gate): enabled only when `XR_SYSTEMONE_URL` is explicitly set to a non-blank URL other than `"off"`.
    public static Optional<String> configuredUrl() {
        var env = System.getenv("XR_SYSTEMONE_URL");
        if (env == null || env.isBlank()) return Optional.empty();
        var trimmed = env.strip();
        return trimmed.equalsIgnoreCase("off") ? Optional.empty() : Optional.of(trimmed);
    }

    public static Optional<Decision> needsIde(Path project, String brief) {
        return configuredUrl().flatMap(url -> needsIde(url, project, brief));
    }

    public static Optional<Decision> needsIde(String url, Path project, String brief) {
        return needsIde(url, project, brief, TIMEOUT);
    }

    public static Optional<Decision> needsIde(String url, Path project, String brief, Duration deadline) {
        if (url == null || url.isBlank() || url.equalsIgnoreCase("off")) return Optional.empty();
        long startNs = System.nanoTime();
        long endNs = startNs + deadline.toNanos();
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            var excerpt = brief == null ? "" : (brief.length() > MAX_BRIEF_CHARS ? brief.substring(0, MAX_BRIEF_CHARS) : brief);
            var state = "Project: " + (project != null && project.getFileName() != null ? project.getFileName() : String.valueOf(project))
                    + "\n\nRequest:\n" + excerpt;
            var question = new LinkedHashMap<String, Object>();
            question.put("type", "noul");
            question.put("instructions", NEEDS_IDE_INSTRUCTIONS);
            var payload = new LinkedHashMap<String, Object>();
            payload.put("state", state);
            payload.put("questions", Map.of("needs_ide", question));

            var client = HttpClient.newBuilder().connectTimeout(deadline).build();
            var req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(deadline)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(payload), StandardCharsets.UTF_8))
                    .build();
            var respFuture = client.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream());
            long rem1 = endNs - System.nanoTime();
            if (rem1 <= 0) {
                respFuture.cancel(true);
                return Optional.empty();
            }
            var resp = respFuture.get(rem1, TimeUnit.NANOSECONDS);
            if (resp.statusCode() != 200) {
                try (var in = resp.body()) { /* close */ }
                return Optional.empty();
            }
            var bodyStream = resp.body();
            var readFuture = CompletableFuture.supplyAsync(() -> {
                try (var in = bodyStream) {
                    return readBounded(in, MAX_BODY_BYTES);
                } catch (IOException e) {
                    return null;
                }
            }, exec);
            long rem2 = endNs - System.nanoTime();
            if (rem2 <= 0) {
                readFuture.cancel(true);
                try { bodyStream.close(); } catch (IOException ignored) {}
                return Optional.empty();
            }
            byte[] raw;
            try {
                raw = readFuture.get(rem2, TimeUnit.NANOSECONDS);
            } catch (Exception e) {
                readFuture.cancel(true);
                try { bodyStream.close(); } catch (IOException ignored) {}
                return Optional.empty();
            }
            if (raw == null) return Optional.empty();
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            return parseNoul(new String(raw, StandardCharsets.UTF_8), "needs_ide")
                    .map(p -> new Decision(p, elapsedMs));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /// Strictly parses a `noul` probability from a `/v1/systemone` response. Rejects non-RFC-8259 numbers (`+0.1`, `.1`), missing fields, non-finite values, and values outside `[0,1]`.
    public static Optional<Double> parseNoul(String jsonText, String questionId) {
        if (jsonText == null || jsonText.isBlank()) return Optional.empty();
        if (!isStrictRfc8259Json(jsonText)) return Optional.empty();
        var parsed = Json.tryParse(jsonText).orElse(null);
        if (!(parsed instanceof Json.Obj root)) return Optional.empty();
        if (!(root.get("answers") instanceof Json.Obj answers)) return Optional.empty();
        if (!(answers.get(questionId) instanceof Json.Obj answer)) return Optional.empty();
        var probNode = answer.get("noul");
        if (!(probNode instanceof Json.Num(var d))) return Optional.empty();
        if (!Double.isFinite(d) || d < 0.0 || d > 1.0) return Optional.empty();
        return Optional.of(d);
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        var out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) return null;
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
