package cn.keevol.keenotes.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static cn.keevol.keenotes.mcp.McpProtocolHandler.*;
import static cn.keevol.keenotes.mcp.McpProtocolVersion.*;

public final class StreamableHttpMcpServerTransport implements HttpHandler {
    static final int MAX_BYTES = 1024 * 1024;
    private final McpProtocolHandler protocol;
    private final ObjectMapper mapper;
    private final ObjectReader reader;

    public StreamableHttpMcpServerTransport(AddNoteTool tool, ObjectMapper mapper, String name, String version) {
        this.protocol = new McpProtocolHandler(tool, name, version);
        this.mapper = mapper;
        this.reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            Reply reply = handleHttp(exchange);
            if (reply.body() == null) {
                exchange.sendResponseHeaders(reply.status(), -1);
                return;
            }
            byte[] data = mapper.writeValueAsBytes(reply.body());
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), data.length);
            exchange.getResponseBody().write(data);
        }
    }

    private Reply handleHttp(HttpExchange exchange) throws IOException {
        Headers headers = exchange.getRequestHeaders();
        if (headers.containsKey("Origin")) {
            int port = exchange.getLocalAddress().getPort();
            List<String> origins = headers.get("Origin");
            if (origins.size() != 1 || !List.of("http://localhost:" + port, "http://127.0.0.1:" + port,
                    "http://[::1]:" + port).contains(origins.getFirst())) {
                return new Reply(403, null);
            }
        }
        if (!"/mcp".equals(exchange.getRequestURI().getRawPath())) return new Reply(404, null);
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "POST");
            return new Reply(405, null);
        }
        String type = headers.getFirst("Content-Type");
        if (type == null || headers.get("Content-Type").size() != 1
                || !type.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
            return new Reply(415, null);
        }
        byte[] bytes = exchange.getRequestBody().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) return new Reply(413, null);
        JsonNode request;
        try {
            request = reader.readTree(bytes);
        } catch (JsonProcessingException e) {
            return error(400, null, -32700, "Parse error");
        }
        if (request == null || request.isMissingNode()) return error(400, null, -32700, "Parse error");
        JsonNode id = request.get("id");
        if (!"2.0".equals(request.path("jsonrpc").textValue()) || !request.path("method").isTextual()
                || request.has("result") || request.has("error")
                || (id != null && !id.isTextual() && !id.isIntegralNumber())) {
            return error(400, id != null && (id.isTextual() || id.isIntegralNumber()) ? id : null,
                    -32600, "Invalid request");
        }
        if (request.has("params") && !request.get("params").isObject()) {
            return error(400, id, -32602, "Invalid params");
        }
        if (id == null) {
            // Never execute a tool from a notification.
            return new Reply(request.get("method").asText().startsWith("notifications/") ? 202 : 400, null);
        }
        try {
            return route(headers, request, id);
        } catch (RuntimeException e) {
            return error(500, id, -32603, "Internal error");
        }
    }

    private Reply route(Headers headers, JsonNode request, JsonNode id) {
        String method = request.get("method").textValue();
        JsonNode params = request.path("params");
        JsonNode meta = params.path("_meta");
        String version = headers.getFirst("MCP-Protocol-Version");
        boolean modern = CURRENT.equals(version) || meta.has(VERSION) || meta.has(CAPABILITIES)
                || headers.containsKey("Mcp-Method") || headers.containsKey("Mcp-Name")
                || method.equals("server/discover");
        if (modern) {
            if (!meta.path(VERSION).isTextual() || !meta.path(CAPABILITIES).isObject()) {
                return error(400, id, -32602, "Missing or invalid request metadata");
            }
            if (!matches(headers, "MCP-Protocol-Version", meta.get(VERSION).textValue())
                    || !matches(headers, "Mcp-Method", method)
                    || !validName(headers, method, params)) {
                return error(400, id, -32020, "Header mismatch");
            }
            if (!CURRENT.equals(version)) return unsupported(id, version);
        } else if (version != null && (!SUPPORTED.contains(version) || headers.get("MCP-Protocol-Version").size() != 1)) {
            return unsupported(id, version);
        }
        return protocol.dispatch(request, modern);
    }

    private static boolean matches(Headers headers, String key, String value) {
        return List.of(value).equals(headers.get(key));
    }

    private static boolean validName(Headers headers, String method, JsonNode params) {
        String key = switch (method) {
            case "tools/call", "prompts/get" -> "name";
            case "resources/read" -> "uri";
            default -> null;
        };
        if (key == null) return !headers.containsKey("Mcp-Name");
        String name = headers.getFirst("Mcp-Name");
        if (name == null || headers.get("Mcp-Name").size() != 1) return false;
        if (name.startsWith("=?base64?") && name.endsWith("?=")) {
            if (name.length() <= 11) return false;
            try {
                name = new String(Base64.getDecoder().decode(name.substring(9, name.length() - 2)), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
        return name.equals(params.path(key).textValue());
    }
}
