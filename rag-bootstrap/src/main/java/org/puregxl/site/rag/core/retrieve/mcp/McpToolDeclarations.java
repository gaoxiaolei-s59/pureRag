package org.puregxl.site.rag.core.retrieve.mcp;

import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.mcp.DefaultMcpToolNamePrefixGenerator;
import org.springframework.ai.mcp.McpConnectionInfo;
import org.springframework.ai.mcp.McpToolNamePrefixGenerator;
import org.springframework.ai.mcp.SyncMcpToolCallback;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * Spring AI 在生成回调名称时传入完整 MCP 工具声明，适配后的 ToolDefinition 只保留名称、描述和参数。
 * 在同一次发现中记录声明和实际分配的名称，避免根据工具前缀或描述猜测读写权限。
 */
@Component
public class McpToolDeclarations implements McpToolNamePrefixGenerator {
    private final DefaultMcpToolNamePrefixGenerator names = new DefaultMcpToolNamePrefixGenerator();
    private final Map<ConnectionTool, String> assignedNames = new HashMap<>();
    private final Map<String, McpSchema.Tool> declarations = new HashMap<>();

    @Override
    public synchronized String prefixedToolName(McpConnectionInfo connection, McpSchema.Tool tool) {
        var server = connection.initializeResult() == null ? null : connection.initializeResult().serverInfo();
        var key = new ConnectionTool(connection.clientInfo(), server, tool.name());
        String name = assignedNames.computeIfAbsent(key, ignored -> names.prefixedToolName(connection, tool));
        declarations.put(name, tool);
        return name;
    }

    /** 无声明、非 MCP 回调或名称不匹配均要求确认；工具列表刷新时使用最新的服务端注解。 */
    public synchronized boolean isReadOnly(ToolCallback callback) {
        if (!(callback instanceof SyncMcpToolCallback mcp)) {
            return false;
        }
        McpSchema.Tool tool = declarations.get(mcp.getToolDefinition().name());
        return tool != null && tool.name().equals(mcp.getOriginalToolName())
                && tool.annotations() != null && Boolean.TRUE.equals(tool.annotations().readOnlyHint());
    }

    private record ConnectionTool(McpSchema.Implementation client, McpSchema.Implementation server, String tool) {
    }
}
