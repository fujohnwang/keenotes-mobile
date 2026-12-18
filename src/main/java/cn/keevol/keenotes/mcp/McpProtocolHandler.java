package cn.keevol.keenotes.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;

import static cn.keevol.keenotes.mcp.McpProtocolVersion.*;
import static com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;

final class McpProtocolHandler {
    private final AddNoteTool tool;
    private final ObjectNode serverInfo;
    private final Semaphore writes = new Semaphore(4);

    McpProtocolHandler(AddNoteTool tool, String name, String version) {
        this.tool = tool;
        this.serverInfo = instance.objectNode().put("name", name).put("version", version);
    }

    record Reply(int status, ObjectNode body) {}

    private static ObjectNode envelope(JsonNode id) {
        ObjectNode body = instance.objectNode().put("jsonrpc", "2.0");
        if (id != null) body.set("id", id);
        return body;
    }

    static Reply error(int status, JsonNode id, int code, String message) {
        ObjectNode body = envelope(id);
        body.putObject("error").put("code", code).put("message", message);
        return new Reply(status, body);
    }

    static Reply unsupported(JsonNode id, String version) {
        Reply reply = error(400, id, -32022, "Unsupported protocol version");
        ObjectNode data = reply.body().withObject("/error/data").put("requested", version);
        SUPPORTED.forEach(data.putArray("supported")::add);
        return reply;
    }

    Reply dispatch(JsonNode request, boolean modern) {
        JsonNode id = request.get("id");
        JsonNode params = request.path("params");
        String method = request.path("method").asText();
        ObjectNode body = envelope(id);
        ObjectNode result = body.putObject("result");
        if (modern) result.put("resultType", "complete");
        if (modern && (method.equals("server/discover") || method.equals("tools/list"))) {
            result.put("ttlMs", 60_000).put("cacheScope", "private");
        }

        if (modern && method.equals("server/discover")) {
            SUPPORTED.forEach(result.putArray("supportedVersions")::add);
            result.putObject("capabilities").putObject("tools");
            result.putObject("_meta").set(PREFIX + "serverInfo", serverInfo);
        } else if (!modern && method.equals("initialize")) {
            if (!params.path("protocolVersion").isTextual()) {
                return error(400, id, -32602, "Missing protocolVersion");
            }
            result.put("protocolVersion", negotiateLegacy(params.get("protocolVersion").asText()));
            result.putObject("capabilities").putObject("tools");
            result.set("serverInfo", serverInfo);
        } else if (method.equals("tools/list")) {
            describeTool(result.putArray("tools").addObject());
        } else if (method.equals("tools/call")) {
            if (!"add_note".equals(params.path("name").textValue())) {
                return error(200, id, -32602, "Unknown tool");
            }
            callTool(params.path("arguments"), result);
        } else if (modern || !method.equals("ping")) {
            return error(modern ? 404 : 200, id, -32601, "Method not found");
        }
        return new Reply(200, body);
    }

    private static void describeTool(ObjectNode tool) {
        tool.put("name", "add_note").put("description", "Add a new note to KeeNotes.");
        ObjectNode schema = tool.putObject("inputSchema").put("type", "object");
        schema.putArray("required").add("content");
        ObjectNode properties = schema.putObject("properties");
        properties.putObject("content").put("type", "string").put("description", "The note content to save");
        properties.putObject("channel").put("type", "string").put("default", "ai-assistant");
        properties.putObject("encrypted").put("type", "boolean").put("default", false)
                .put("description", "Whether the content is already encrypted");
    }

    private void callTool(JsonNode args, ObjectNode result) {
        if (!args.path("content").isTextual() || args.get("content").textValue().isBlank()
                || (args.has("channel") && !args.get("channel").isTextual())
                || (args.has("encrypted") && !args.get("encrypted").isBoolean())) {
            toolError(result, "Expected non-blank content, optional string channel and boolean encrypted");
            return;
        }
        if (!writes.tryAcquire()) {
            toolError(result, "Too many concurrent writes. Try again later.");
            return;
        }
        try {
            Map<String, Object> input = new HashMap<>();
            input.put("content", args.get("content").textValue());
            if (args.has("channel")) input.put("channel", args.get("channel").textValue());
            if (args.has("encrypted")) input.put("encrypted", args.get("encrypted").booleanValue());
            McpToolResult output = tool.execute(input);
            result.put("isError", output.isError());
            var content = result.putArray("content");
            for (var item : output.content()) {
                content.addObject().put("type", item.type()).put("text", item.text());
            }
        } finally {
            writes.release();
        }
    }

    private static void toolError(ObjectNode result, String message) {
        result.put("isError", true).putArray("content").addObject().put("type", "text").put("text", message);
    }
}
