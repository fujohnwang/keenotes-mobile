package cn.keevol.keenotes.mcp;

import cn.keevol.keenotes.mobilefx.ApiServiceV2;
import cn.keevol.keenotes.mobilefx.utils.DateTimeUtil;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * MCP Tool for adding notes to KeeNotes
 */
public class AddNoteTool {

    private final ApiServiceV2 apiService;
    
    public AddNoteTool(ApiServiceV2 apiService) {
        this.apiService = apiService;
    }
    
    /**
     * Execute the tool with given arguments
     */
    public McpToolResult execute(Map<String, Object> arguments) {
        // Extract parameters
        String content = (String) arguments.get("content");
        String channel = (String) arguments.getOrDefault("channel", "ai-assistant");
        Boolean encrypted = (Boolean) arguments.getOrDefault("encrypted", false);
        
        // Validate content
        if (content == null || content.isBlank()) {
            return new McpToolResult(
                List.of(McpToolResult.ContentItem.text("✗ Error: Note content cannot be empty")),
                true
            );
        }
        
        // Generate timestamp (UTC)
        String timestamp = DateTimeUtil.getCurrentUtcTimestamp();
        
        try {
            CompletableFuture<ApiServiceV2.ApiResult> future;
            if (encrypted) {
                // Content is already encrypted, send directly
                future = apiService.postNoteDirectly(content, channel, timestamp);
            } else {
                // Content is plain text, use E2EE encryption
                future = apiService.postNote(content, channel, timestamp);
            }
            
            ApiServiceV2.ApiResult result = future.get(30, TimeUnit.SECONDS);
            
            if (result.success()) {
                String message = String.format("✓ Note saved successfully to KeeNotes (channel: %s)", channel);
                return new McpToolResult(
                    List.of(McpToolResult.ContentItem.text(message)),
                    false
                );
            } else {
                String message = String.format("✗ Failed to save note: %s", result.message());
                return new McpToolResult(
                    List.of(McpToolResult.ContentItem.text(message)),
                    true
                );
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            String message = "✗ Could not confirm note save. Check KeeNotes before retrying.";
            return new McpToolResult(
                List.of(McpToolResult.ContentItem.text(message)),
                true
            );
        }
    }
}
