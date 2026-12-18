package cn.keevol.keenotes.mcp;

import java.util.List;

final class McpProtocolVersion {
    static final String CURRENT = "2026-07-28";
    private static final String LATEST_LEGACY = "2025-11-25";
    static final List<String> SUPPORTED = List.of(CURRENT, LATEST_LEGACY, "2025-06-18", "2025-03-26", "2024-11-05");
    static final String PREFIX = "io.modelcontextprotocol/";
    static final String VERSION = PREFIX + "protocolVersion";
    static final String CAPABILITIES = PREFIX + "clientCapabilities";

    // initialize only negotiates handshake-based revisions.
    static String negotiateLegacy(String requested) {
        return SUPPORTED.contains(requested) && !CURRENT.equals(requested) ? requested : LATEST_LEGACY;
    }

    private McpProtocolVersion() {}
}
