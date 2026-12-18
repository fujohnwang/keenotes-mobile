package cn.keevol.keenotes.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class McpHttpTest {
    private static final String VERSION = "2026-07-28";
    private static final String META = "io.modelcontextprotocol/";
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    private final AtomicInteger calls = new AtomicInteger();
    private final CountDownLatch entered = new CountDownLatch(4);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AddNoteTool fake = new AddNoteTool(null) {
        @Override
        public McpToolResult execute(Map<String, Object> arguments) {
            calls.incrementAndGet();
            if ("blocked".equals(arguments.get("content"))) {
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return new McpToolResult(List.of(McpToolResult.ContentItem.text("mock saved")), false);
        }
    };
    private SimpleMcpServer.Listener listener;
    private URI uri;

    @Before public void start() throws Exception {
        listener = SimpleMcpServer.listen(0, fake);
        uri = URI.create("http://localhost:" + listener.server().getAddress().getPort() + "/mcp");
    }

    @After public void close() {
        release.countDown();
        if (listener != null) listener.close();
        client.close();
    }

    private ObjectNode rpc(String method) {
        ObjectNode request = json.createObjectNode().put("jsonrpc", "2.0").put("id", "id-1").put("method", method);
        ObjectNode params = request.putObject("params");
        if (method.equals("tools/call")) {
            params.put("name", "add_note").putObject("arguments").put("content", "private test note");
        }
        return request;
    }

    private HttpRequest.Builder post(String payload) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json, text/event-stream")
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(payload));
    }

    private HttpRequest.Builder modern(ObjectNode request) {
        request.withObject("/params/_meta").put(META + "protocolVersion", VERSION)
                .putObject(META + "clientCapabilities");
        var builder = post(request.toString()).header("MCP-Protocol-Version", VERSION)
                .header("Mcp-Method", request.get("method").asText());
        if (request.at("/params/name").isTextual()) builder.header("Mcp-Name", request.at("/params/name").asText());
        return builder;
    }

    private JsonNode send(HttpRequest.Builder builder, int status) throws Exception {
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(response.body(), status, response.statusCode());
        if (response.body().isEmpty()) return null;
        assertEquals("application/json", response.headers().firstValue("Content-Type").orElseThrow());
        return json.readTree(response.body());
    }

    @Test public void directCallAndDiscovery() throws Exception {
        JsonNode reply = send(modern(rpc("tools/call")), 200);
        assertEquals("id-1", reply.get("id").asText());
        assertEquals("complete", reply.at("/result/resultType").asText());
        assertEquals("mock saved", reply.at("/result/content/0/text").asText());
        assertFalse(reply.toString().contains("private test note"));
        assertEquals(1, calls.get());
        JsonNode result = send(modern(rpc("server/discover")), 200).get("result");
        assertTrue(result.at("/capabilities/tools").isObject());
        assertEquals(VERSION, result.at("/supportedVersions/0").asText());
        assertEquals("keenotes-mcp-server", result.path("_meta").path(META + "serverInfo").path("name").asText());
        JsonNode list = send(modern(rpc("tools/list")), 200).get("result");
        assertEquals("add_note", list.at("/tools/0/name").asText());
        for (JsonNode cacheable : List.of(result, list)) {
            assertEquals("private", cacheable.get("cacheScope").asText());
            assertTrue(cacheable.get("ttlMs").isIntegralNumber());
        }
        assertEquals(-32601, send(modern(rpc("unknown")), 404).at("/error/code").asInt());
    }

    @Test public void legacyClients() throws Exception {
        for (String version : List.of("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25")) {
            ObjectNode init = rpc("initialize");
            init.withObject("/params").put("protocolVersion", version);
            assertEquals(version, send(post(init.toString()), 200).at("/result/protocolVersion").asText());
            ObjectNode notification = rpc("notifications/initialized");
            notification.remove("id");
            assertNull(send(post(notification.toString()), 202));
            for (String method : List.of("ping", "tools/list", "tools/call")) {
                var request = post(rpc(method).toString());
                if (version.compareTo("2025-06-18") >= 0) request.header("MCP-Protocol-Version", version);
                JsonNode reply = send(request, 200);
                assertTrue(reply.has("result"));
                assertFalse(reply.get("result").has("resultType"));
            }
        }
        assertEquals(4, calls.get());
    }

    @Test public void invalidHeadersAndVersionsNeverWrite() throws Exception {
        ObjectNode call = rpc("tools/call");
        for (String key : List.of("Mcp-Name", "Mcp-Method", "MCP-Protocol-Version")) {
            assertEquals(-32020, send(modern(call).setHeader(key, "wrong"), 400).at("/error/code").asInt());
        }
        assertEquals(-32020, send(post(call.toString()), 400).at("/error/code").asInt());
        call.withObject("/params/_meta").put(META + "protocolVersion", "2099-01-01");
        JsonNode error = send(post(call.toString()).header("MCP-Protocol-Version", "2099-01-01")
                .header("Mcp-Method", "tools/call").header("Mcp-Name", "add_note"), 400).get("error");
        assertEquals(-32022, error.get("code").asInt());
        assertEquals(VERSION, error.at("/data/supported/0").asText());
        assertEquals(-32602, send(post(rpc("tools/call").toString()).header("MCP-Protocol-Version", VERSION),
                400).at("/error/code").asInt());
        assertEquals(0, calls.get());
    }

    @Test public void encodedToolNameAndPrivateLogging() throws Exception {
        var output = new java.io.ByteArrayOutputStream();
        var stdout = System.out;
        var stderr = System.err;
        try (var capture = new java.io.PrintStream(output)) {
            System.setOut(capture);
            System.setErr(capture);
            send(modern(rpc("tools/call")).setHeader("Mcp-Name", "=?base64?YWRkX25vdGU=?=")
                    .header("Origin", "http://localhost:" + uri.getPort()), 200);
            send(modern(rpc("tools/call")).setHeader("Mcp-Name", "=?base64?%?="), 400);
        } finally {
            System.setOut(stdout);
            System.setErr(stderr);
        }
        assertEquals(1, calls.get());
        assertFalse(output.toString().contains("private test note"));
    }

    @Test public void invalidInputAndHttpBoundaries() throws Exception {
        send(HttpRequest.newBuilder(uri).GET(), 405);
        send(post("{}").setHeader("Content-Type", "text/plain"), 415);
        send(post(" ".repeat(1024 * 1024 + 1)), 413);
        send(modern(rpc("tools/call")).header("Origin", "https://evil.example"), 403);
        assertEquals(-32700, send(post("{"), 400).at("/error/code").asInt());
        assertEquals(-32600, send(post("[]"), 400).at("/error/code").asInt());
        ObjectNode call = rpc("tools/call");
        call.withObject("/params/arguments").put("encrypted", "true");
        assertTrue(send(modern(call), 200).at("/result/isError").asBoolean());
        call.withObject("/params").put("name", "missing");
        assertEquals(-32602, send(modern(call), 200).at("/error/code").asInt());
        call.remove("id");
        send(post(call.toString()), 400);
        assertEquals(0, calls.get());
    }

    @Test public void boundedWritesDoNotBlockDiscovery() throws Exception {
        ObjectNode call = rpc("tools/call");
        call.withObject("/params/arguments").put("content", "blocked");
        for (int i = 0; i < 4; i++) {
            client.sendAsync(modern(call.put("id", i)).build(), HttpResponse.BodyHandlers.discarding());
        }
        assertTrue(entered.await(4, TimeUnit.SECONDS));
        assertTrue(send(modern(rpc("tools/list")), 200).has("result"));
        assertTrue(send(modern(rpc("tools/call")), 200).at("/result/isError").asBoolean());
        assertEquals(4, calls.get());
        release.countDown();
    }

    @Test public void restartReleasesPort() throws Exception {
        listener.close();
        assertTrue(listener.executor().isShutdown());
        listener = SimpleMcpServer.listen(uri.getPort(), fake);
        assertTrue(send(modern(rpc("tools/list")), 200).has("result"));
    }
}
