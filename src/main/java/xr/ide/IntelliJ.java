package xr.ide;

import xr.cli.UserError;
import xr.decide.SystemOne;
import xr.harness.Zcode;
import xr.harness.Agy;
import xr.json.Json;
import xr.session.Kind;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static xr.cli.Env.home;

// ---------------------------------------------------------------- IntelliJ preflight

/// Verifies, before any model turn is spent, that IntelliJ is up, the project is open and indexed, and the facade starts against it. Every failure names the fix.
public final class IntelliJ {
    static final String INDEX_URL = System.getenv().getOrDefault("XR_INDEX_URL", "http://127.0.0.1:29170/index-mcp/streamable-http");
    static final String NATIVE_URL = System.getenv().getOrDefault("XR_NATIVE_URL", "http://127.0.0.1:64342/stream");
    public static final String DEFAULT_FACADE_URL = "http://127.0.0.1:29171/mcp";

    /// Configured HTTP facade URL from XR_FACADE_URL, if set and non-blank.
    public static Optional<String> facadeUrlEnv() {
        var env = System.getenv("XR_FACADE_URL");
        return env != null && !env.isBlank() ? Optional.of(env.strip()) : Optional.empty();
    }

    /// Maps a base facade HTTP URL (`/mcp`) to `/mcp-ro` for read-only sessions, or keeps `/mcp` for edit sessions.
    public static String facadeEndpointUrl(String baseUrl, boolean edits) {
        if (edits) {
            return baseUrl.endsWith("/mcp-ro") ? baseUrl.substring(0, baseUrl.length() - 3) : baseUrl;
        }
        return baseUrl.endsWith("/mcp") ? baseUrl + "-ro" : baseUrl;
    }
    /// The IdeaFacade4J launcher: XR_FACADE, else sibling `../local-ai-tools/servers/IdeaFacade4J/bin/idea-facade4j` or `../../servers/IdeaFacade4J/bin/idea-facade4j`.
    public static Path facade() {
        var env = System.getenv("XR_FACADE");
        if (env != null && !env.isEmpty()) return Path.of(env);
        var sibling = home().resolve("../local-ai-tools/servers/IdeaFacade4J/bin/idea-facade4j").normalize();
        if (Files.isExecutable(sibling)) return sibling;
        return home().resolve("../../servers/IdeaFacade4J/bin/idea-facade4j").normalize();
    }

    /// The facade tools a read-only session may call. Sessions that edit also get [#EDIT_TOOLS].
    static final List<String> READ_TOOLS = List.of("find", "symbol", "read_batch", "diagnostics", "test", "project_outline",
            "structural_search", "search_text", "idea_facade_status");
    static final List<String> EDIT_TOOLS = List.of("refactor", "edit");

    public static List<String> facadeTools(boolean edits) {
        if (!edits) return READ_TOOLS;
        var all = new java.util.ArrayList<>(READ_TOOLS);
        all.addAll(EDIT_TOOLS);
        return List.copyOf(all);
    }

    /// The idea-facade4j entry of a .mcp.json: either Streamable HTTP (`url`) or stdio (`command`, `args`, `env`).
    public record Server(Optional<String> url, String command, List<String> args, Map<String, String> env) {
        public Server(String command, List<String> args, Map<String, String> env) {
            this(Optional.empty(), command, args, env);
        }

        public static Server http(String url) {
            return new Server(Optional.of(url), null, List.of(), Map.of());
        }
    }

    public static Server facadeServer(Path mcpJson) throws IOException {
        var envUrl = facadeUrlEnv();
        if (envUrl.isPresent()) return Server.http(envUrl.get());
        return facadeServerFromFile(mcpJson);
    }

    /// Reads the idea-facade4j entry directly from `.mcp.json` without `XR_FACADE_URL` override (used to validate what `omp` actually loads).
    public static Server facadeServerFromFile(Path mcpJson) throws IOException {
        if (Json.parse(Files.readString(mcpJson)) instanceof Json.Obj root && root.get("mcpServers") instanceof Json.Obj servers
                && servers.get("idea-facade4j") instanceof Json.Obj s) {
            if (s.str("url") != null && !s.str("url").isBlank()) {
                return Server.http(s.str("url"));
            }
            if (s.str("command") != null) {
                var args = s.get("args") instanceof Json.Arr(List<Json> items)
                        ? items.stream().map(i -> i instanceof Json.Str(var v) ? v : Json.render(i)).toList() : List.<String>of();
                var env = new java.util.LinkedHashMap<String, String>();
                if (s.get("env") instanceof Json.Obj(Map<String, Json> fields)) {
                    fields.forEach((k, v) -> env.put(k, v instanceof Json.Str(var t) ? t : Json.render(v)));
                }
                return new Server(Optional.empty(), s.str("command"), args, env);
            }
        }
        throw new UserError(mcpJson + " has no idea-facade4j entry with a url or command");
    }

    /// The env a facade process needs to reach IntelliJ.
    public static void facadeEnv(Map<String, String> env) {
        env.put("IDEA_FACADE_INDEX_URL", INDEX_URL);
        env.put("IDEA_FACADE_NATIVE_URL", NATIVE_URL);
    }

    /// The MCP stdio handshake: initialize, then the initialized notification.
    public static void handshake(java.io.Writer out, String client) throws IOException {
        out.write(Json.write(Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params", Map.of("protocolVersion", "2025-06-18",
                "capabilities", Map.of(), "clientInfo", Map.of("name", client, "version", "1")))) + "\n");
        out.write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n");
    }
    static final Duration INDEX_WAIT = Duration.ofMinutes(3);

    public static void preflight(Path project) throws IOException, InterruptedException {
        if (!project.isAbsolute() || !Files.isDirectory(project)) {
            throw new UserError("project must be an existing absolute directory: " + project);
        }
        var index = HttpMcp.connect(INDEX_URL, "IntelliJ Index MCP",
                "is IntelliJ running with Settings › Tools › Index MCP Server enabled?");
        HttpMcp.connect(NATIVE_URL, "IntelliJ native MCP", "enable Settings › Tools › MCP Server in IntelliJ");

        var status = index.call("ide_project_status", Map.of("project_path", project.toString()));
        if (status.isError()) {
            var detail = status.json() instanceof Json.Obj o ? o : null;
            var msg = new StringBuilder(project + " is not an open IntelliJ project");
            if (detail != null) {
                Optional.ofNullable(detail.str("message")).ifPresent(m -> msg.append("\n  ").append(m));
                Optional.ofNullable(detail.str("hint")).ifPresent(h -> msg.append("\n  hint: ").append(h));
                if (detail.get("available_projects") instanceof Json.Arr(List<Json> open)) {
                    msg.append("\n  open in IntelliJ (pass one of these, or a module path inside one):");
                    open.forEach(p -> {
                        if (p instanceof Json.Obj po) msg.append("\n    ").append(po.str("path"));
                    });
                }
            } else {
                msg.append(": ").append(status.text());
            }
            throw new UserError(msg.toString());
        }

        var deadline = Instant.now().plus(INDEX_WAIT);
        while (true) {
            var idx = index.call("ide_index_status", Map.of("project_path", project.toString()));
            var busy = idx.json() instanceof Json.Obj o
                    && (o.get("isDumbMode") instanceof Json.Bool(var d) && d || o.get("isIndexing") instanceof Json.Bool(var i) && i);
            if (!busy) break;
            if (Instant.now().isAfter(deadline)) {
                throw new UserError("IntelliJ is still indexing " + project + " after " + INDEX_WAIT.toMinutes() + "m; retry when indexing finishes");
            }
            System.err.println("xr: IntelliJ is indexing; waiting...");
            Thread.sleep(3000);
        }
        probeFacade(project);
    }

    /// Starts the facade (or probes the HTTP daemon when configured) and completes an MCP handshake + tools/list.
    static void probeFacade(Path project) throws IOException, InterruptedException {
        var httpUrl = facadeUrlEnv();
        if (httpUrl.isEmpty()) {
            var cfg = facadeConfig(project);
            if (cfg.isPresent()) {
                var srv = facadeServer(cfg.get());
                httpUrl = srv.url();
            }
        }
        if (httpUrl.isPresent()) {
            var mcp = HttpMcp.connect(httpUrl.get(), "IdeaFacade4J HTTP daemon", "is idea-facade4j.service running?");
            var tools = mcp.listTools();
            if (tools.isEmpty()) throw new UserError("IdeaFacade4J HTTP daemon returned no tools");
            return;
        }
        var launcher = facade();
        if (!Files.isExecutable(launcher)) {
            throw new UserError("IdeaFacade4J launcher missing: " + launcher + " (build it with ./mvnw package)");
        }
        var err = Files.createTempFile("xr-facade", ".err");
        var pb = new ProcessBuilder(launcher.toString()).redirectError(err.toFile());
        facadeEnv(pb.environment());
        var proc = pb.start();
        var in = proc.inputReader(StandardCharsets.UTF_8);
        var out = proc.outputWriter(StandardCharsets.UTF_8);
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        try {
            handshake(out, "xr-preflight");
            out.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}\n");
            out.flush();
            var reader = executor.submit(() -> {
                String line;
                while ((line = in.readLine()) != null) {
                    if (Json.tryParse(line).orElse(null) instanceof Json.Obj m && m.num("id") == 2) return m;
                }
                return null;
            });
            Json.Obj reply;
            try {
                reply = reader.get(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                throw new UserError("IdeaFacade4J did not answer tools/list within 30s; stderr: " + tail(err));
            } catch (java.util.concurrent.ExecutionException e) {
                throw new UserError("IdeaFacade4J sent unreadable output: " + e.getCause().getMessage());
            }
            if (reply == null) {
                throw new UserError(facadeCrash(tail(err)));
            }
            if (!(reply.get("result") instanceof Json.Obj r) || !(r.get("tools") instanceof Json.Arr(List<Json> tools)) || tools.isEmpty()) {
                throw new UserError("IdeaFacade4J returned no tools");
            }
        } finally {
            // Kill the facade first: that ends a readLine still blocked on its stdout, so the reader task, the executor and the streams can close.
            proc.descendants().forEach(ProcessHandle::destroyForcibly);
            proc.destroyForcibly();
            executor.close();
            in.close();
            out.close();
            Files.deleteIfExists(err);
        }
    }

    static String facadeCrash(String stderr) {
        var m = java.util.regex.Pattern.compile("unknown upstream tool '([\\w-]+)'").matcher(stderr);
        if (m.find()) {
            var tool = m.group(1);
            var where = tool.startsWith("ide_") ? "Settings › Tools › Index MCP Server › Exposed Tools" : "Settings › Tools › MCP Server";
            return "IdeaFacade4J exited: IntelliJ does not expose '" + tool + "'. Enable it in " + where + " (then rerun; more may follow)";
        }
        return "IdeaFacade4J exited during startup: " + stderr;
    }

    static String tail(Path p) throws IOException {
        var lines = Files.readAllLines(p).stream().filter(l -> !l.startsWith("SLF4J")).toList();
        return String.join("\n", lines.subList(Math.max(0, lines.size() - 5), lines.size()));
    }

    /// The tools of this turn. `require` and `strict` preflight and fail if IntelliJ is not ready; `strict` also drops built-in search. `auto` preflights only when a .mcp.json registers idea-facade4j (and on turn 1 may skip IDE tools via System One when `P(needs_ide) < 0.25`), and otherwise runs without IDE tools after one warning.
    public static Ide.Nav nav(Kind.Agent kind, Path project) throws IOException, InterruptedException {
        return nav(kind, project, Optional.empty(), Optional.empty());
    }

    public static Ide.Nav nav(Kind.Agent kind, Path project, Optional<String> turn1Brief, Optional<Ide.Nav> inheritedNav) throws IOException, InterruptedException {
        var mode = kind.ide();
        if (kind.harness() instanceof Agy) {
            // Always run ambient-server safety checks FIRST — XR_NO_IDE=1 must never bypass read-only protection.
            var mcpList = Agy.loadMcpList();
            var violation = Agy.validateAmbientMcp(mcpList, kind);
            if (violation.isPresent()) throw new UserError(violation.get());
            if ("1".equals(System.getenv("XR_NO_IDE")) || mode == Ide.OFF || !Agy.hasEnabledFacade(mcpList)) return Ide.Nav.NONE;
            if (mode == Ide.REQUIRE) {
                IntelliJ.preflight(project);
                return Ide.Nav.IDE;
            }
            try {
                IntelliJ.preflight(project);
                return Ide.Nav.IDE;
            } catch (UserError e) {
                System.err.println("xr: --ide auto: IntelliJ not ready (" + e.getMessage().lines().findFirst().orElse("")
                        + "); running without IDE tools");
                return Ide.Nav.NONE;
            }
        }
        if ("1".equals(System.getenv("XR_NO_IDE")) || mode == Ide.OFF) return Ide.Nav.NONE;
        var required = mode == Ide.REQUIRE || mode == Ide.STRICT;
        if (kind.harness() instanceof Zcode) return Ide.Nav.NONE; // no facade wiring yet; auto runs without IDE tools
        var cfg = facadeConfig(project);
        if (cfg.isEmpty()) {
            if (required) {
                throw new UserError("--ide " + mode.key() + " needs a .mcp.json that registers idea-facade4j in " + project
                        + " or a parent up to the git top-level");
            }
            return Ide.Nav.NONE;
        }
        // Omp loads project .mcp.json directly (ignoring XR_FACADE_URL) and cannot rewrite HTTP URLs per turn.
        if (kind.harness() instanceof xr.harness.Omp && !kind.edits()) {
            var srv = facadeServerFromFile(cfg.get());
            if (srv.url().isPresent() && !srv.url().get().endsWith("/mcp-ro")) {
                throw new UserError("omp " + kind.key() + " is read-only, but " + cfg.get() + " points idea-facade4j at mutating "
                        + srv.url().get() + " (point .mcp.json at /mcp-ro or stdio, which respects IDEA_FACADE_READ_ONLY=true)");
            }
        }
        if (required) {
            IntelliJ.preflight(project);
            return mode == Ide.STRICT ? Ide.Nav.IDE_ONLY : Ide.Nav.IDE;
        }
        // Under --ide auto, follow-up turns inherit turn 1's resolved Ide.Nav unless --ide was explicitly overridden.
        if (inheritedNav.isPresent()) {
            if (!inheritedNav.get().ide()) return Ide.Nav.NONE;
        } else if (turn1Brief.isPresent()) {
            var decision = SystemOne.needsIde(project, turn1Brief.get());
            if (decision.isPresent() && decision.get().yesProb() < SystemOne.IDE_SKIP_THRESHOLD) {
                System.err.printf("xr: --ide auto: System One needs_ide=%.2f (<%.2f, %dms); skipping IDE tools%n",
                        decision.get().yesProb(), SystemOne.IDE_SKIP_THRESHOLD, decision.get().latencyMs());
                return Ide.Nav.NONE;
            }
        }
        try {
            IntelliJ.preflight(project);
            return Ide.Nav.IDE;
        } catch (UserError e) {
            System.err.println("xr: --ide auto: IntelliJ not ready (" + e.getMessage().lines().findFirst().orElse("")
                    + "); running without IDE tools");
            return Ide.Nav.NONE;
        }
    }

    /// The .mcp.json in the project, or in a parent up to and including the git top-level, that registers idea-facade4j.
    public static Optional<Path> facadeConfig(Path project) throws IOException {
        for (var dir = project; dir != null; dir = dir.getParent()) {
            var mcp = dir.resolve(".mcp.json");
            if (Files.isRegularFile(mcp) && Json.tryParse(Files.readString(mcp)).orElse(null) instanceof Json.Obj o
                    && o.get("mcpServers") instanceof Json.Obj servers && servers.get("idea-facade4j") != null) {
                return Optional.of(mcp);
            }
            if (Files.exists(dir.resolve(".git"))) break;
        }
        return Optional.empty();
    }
}
