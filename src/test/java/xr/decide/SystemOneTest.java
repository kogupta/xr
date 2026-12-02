package xr.decide;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import xr.ide.IntelliJ;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SystemOneTest {

    @Test
    void strictParsingRejectsMissingMalformedAndOutOfRangeValues() {
        assertEquals(0.42, SystemOne.parseNoul("{\"answers\":{\"needs_ide\":{\"type\":\"noul\",\"noul\":0.42}}}", "needs_ide").orElseThrow(), 1e-9);
        assertTrue(SystemOne.parseNoul("{\"answers\":{\"needs_ide\":{\"type\":\"noul\",\"noul\":+0.1}}}", "needs_ide").isEmpty(), "leading + rejected");
        assertTrue(SystemOne.parseNoul("{\"noul\":0.9,\"answers\":{\"needs_ide\":{\"type\":\"noul\",\"noul\":+0.1}}}", "needs_ide").isEmpty(), "decoy noul cannot mask malformed target");
        assertTrue(SystemOne.parseNoul("{\"note\":\"bad\\qescape\",\"answers\":{\"needs_ide\":{\"type\":\"noul\",\"noul\":0.1}}}", "needs_ide").isEmpty(), "invalid JSON escape rejected");
        assertTrue(SystemOne.parseNoul("\f{\"answers\":{\"needs_ide\":{\"type\":\"noul\",\"noul\":0.1}}}", "needs_ide").isEmpty(), "form-feed whitespace rejected");
        assertTrue(SystemOne.parseNoul("{\"answers\":{\"needs_ide\":{\"type\":\"noul\",\"noul\":.1}}}", "needs_ide").isEmpty(), "leading . rejected");
        assertTrue(SystemOne.parseNoul("{\"answers\":{\"needs_ide\":{\"type\":\"noul\"}}}", "needs_ide").isEmpty());
        assertTrue(SystemOne.parseNoul("{\"answers\":{\"needs_ide\":{\"type\":\"noul\",\"noul\":-0.1}}}", "needs_ide").isEmpty());
        assertTrue(SystemOne.parseNoul("{\"answers\":{\"needs_ide\":{\"type\":\"noul\",\"noul\":1.2}}}", "needs_ide").isEmpty());
        assertTrue(SystemOne.parseNoul("{\"answers\":{\"needs_ide\":{\"type\":\"noul\",\"noul\":\"0.2\"}}}", "needs_ide").isEmpty());
        assertTrue(SystemOne.parseNoul("{truncated", "needs_ide").isEmpty());
        assertTrue(SystemOne.parseNoul("", "needs_ide").isEmpty());
    }

    @Test
    void stalledResponseBodyRespectsTotalDeadline() throws Exception {
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/systemone", ex -> {
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, 0); // chunked
            try (var out = ex.getResponseBody()) {
                out.write("{\"answers\":".getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(3000);
            } catch (InterruptedException ignored) {}
        });
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/systemone";
            long t0 = System.nanoTime();
            var res = SystemOne.needsIde(url, Path.of("/tmp/xr"), "brief", java.time.Duration.ofMillis(250));
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(res.isEmpty());
            assertTrue(elapsedMs < 1500, "stalled body should abort near deadline, took " + elapsedMs + "ms");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void httpClientHandlesValidMalformedOversizedAndUnreachable() throws Exception {
        var responseBody = new AtomicReference<>("{\"answers\":{\"needs_ide\":{\"type\":\"noul\",\"noul\":0.11}}}");
        var status = new AtomicReference<>(200);
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/systemone", ex -> {
            byte[] bytes = responseBody.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status.get(), bytes.length);
            try (var out = ex.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/systemone";
            var ok = SystemOne.needsIde(url, Path.of("/tmp/xr"), "Fix README typo");
            assertTrue(ok.isPresent());
            assertEquals(0.11, ok.get().yesProb(), 1e-9);

            // Non-200 -> fail-open empty
            status.set(503);
            assertTrue(SystemOne.needsIde(url, Path.of("/tmp/xr"), "Fix README typo").isEmpty());

            // Oversized (>64 KiB) -> fail-open empty
            status.set(200);
            responseBody.set("{\"pad\":\"" + "x".repeat(70000) + "\",\"answers\":{\"needs_ide\":{\"noul\":0.1}}}");
            assertTrue(SystemOne.needsIde(url, Path.of("/tmp/xr"), "Fix README typo").isEmpty());

            // Unreachable -> fail-open empty
            assertTrue(SystemOne.needsIde("http://127.0.0.1:1/v1/systemone", Path.of("/tmp/xr"), "Fix README typo").isEmpty());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void facadeEndpointUrlMapsReadOnlyAndEditEndpoints() {
        assertEquals("http://127.0.0.1:29171/mcp-ro", IntelliJ.facadeEndpointUrl("http://127.0.0.1:29171/mcp", false));
        assertEquals("http://127.0.0.1:29171/mcp", IntelliJ.facadeEndpointUrl("http://127.0.0.1:29171/mcp", true));
        assertEquals("http://127.0.0.1:29171/mcp", IntelliJ.facadeEndpointUrl("http://127.0.0.1:29171/mcp-ro", true));
    }
}
