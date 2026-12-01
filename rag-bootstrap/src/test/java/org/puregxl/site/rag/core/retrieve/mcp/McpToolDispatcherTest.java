package org.puregxl.site.rag.core.retrieve.mcp;

import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.puregxl.site.infra.chat.LLMService;
import org.puregxl.site.infra.framework.convention.ChatRequest;
import org.puregxl.site.rag.confirm.ConfirmCall;
import org.puregxl.site.rag.core.intent.IntentClassifier;
import org.puregxl.site.rag.core.intent.IntentNode;
import org.puregxl.site.rag.enums.IntentKind;
import org.springframework.ai.mcp.McpConnectionInfo;
import org.springframework.ai.mcp.SyncMcpToolCallback;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class McpToolDispatcherTest {
    private final McpToolDeclarations declarations = new McpToolDeclarations();
    private final IntentClassifier classifier = mock(IntentClassifier.class);
    private final LLMService llm = mock(LLMService.class);
    private final String questionSchema = """
            {"type":"object","properties":{"question":{"type":"string"},"topK":{"type":"integer"}}}
            """;
    private final String accountSchema = """
            {"type":"object","properties":{"userId":{"type":"integer"},"reason":{"type":"string"}}}
            """;

    @Test
    void directCallCannotExecuteCallbackWithoutReadOnlyDeclaration() {
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder()
                .name("read_query").description("只读查询").inputSchema("{}").build());
        McpToolDispatcher dispatcher = dispatcher(callback);

        assertThat(dispatcher.call("read_query", "执行", 3)).isEmpty();
        assertThat(dispatcher.dispatch(node("read_query", 0), "执行", 3, null).pendingCall()).isNotNull();
        verify(callback, never()).call(anyString());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = false)
    void missingOrFalseHintDefersWithoutExecuting(Boolean readOnly) {
        SyncMcpToolCallback callback = register("read_query", readOnly, "rag", questionSchema);
        McpToolDispatcher dispatcher = dispatcher(callback);

        var deferred = dispatcher.dispatch(node("read_query", 0), "查询", 2, "7");

        assertThat(deferred.pendingCall()).isEqualTo(new ConfirmCall("read_query", "申请", "{\"question\":\"查询\",\"topK\":2}"));
        assertThat(dispatcher.call(node("read_query", 0), "查询", 2)).isEmpty();
        verify(callback, never()).call(anyString());
    }

    @Test
    void callBuildsJsonArgumentsFromReadOnlySchemaAndReturnsToolResult() {
        var callback = register("rag_answer", true, "rag", questionSchema);
        String arguments = "{\"question\":\"缓考申请需要什么材料\",\"topK\":2}";
        when(callback.call(arguments)).thenReturn("需要证明材料");
        McpToolDispatcher dispatcher = dispatcher(callback);

        assertThat(dispatcher.call("rag_answer", "缓考申请需要什么材料", 2)).isEqualTo("需要证明材料");
        verify(callback).call(arguments);
    }

    @Test
    void sameNamedToolsUseDistinctSpringNamesAndRefreshKeepsThePolicyBoundToItsConnection() {
        var read = register("rag_answer", true, "rag", questionSchema);
        var write = register("rag_answer", false, "other", questionSchema);
        assertThat(write.getToolDefinition().name()).isNotEqualTo(read.getToolDefinition().name());
        var refreshed = register("rag_answer", true, "other", questionSchema);
        assertThat(refreshed.getToolDefinition().name()).isEqualTo(write.getToolDefinition().name());
        register("rag_answer", false, "other", questionSchema);

        var outcome = dispatcher(read, refreshed).dispatch(node(refreshed.getToolDefinition().name(), 0), "查询", 3, "7");

        assertThat(declarations.isReadOnly(read)).isTrue();
        assertThat(outcome.pendingCall().name()).isEqualTo(write.getToolDefinition().name());
        verify(refreshed, never()).call(anyString());
    }

    @Test
    void explicitConfirmationFreezesUserArgumentsAndExecutesOnlyTheApprovedSnapshot() {
        var callback = register("resume_list_by_user_id", true, "rag", accountSchema);
        var node = node("resume_list_by_user_id", 1);
        node.setParamPromptTemplate("只返回 JSON");
        when(llm.chat(any(ChatRequest.class))).thenReturn("{\"userId\":42,\"reason\":\"检查\",\"outsideSchema\":true}");
        when(classifier.queryIntentNodes()).thenReturn(List.of(node));
        McpToolDispatcher dispatcher = dispatcher(callback);

        var prepared = dispatcher.dispatch(node, "查询用户42", 3, "7");
        assertThat(prepared.pendingCall().arguments()).isEqualTo("{\"userId\":7,\"reason\":\"检查\"}");
        assertThat(dispatcher.call("resume_list_by_user_id", "查询用户42", 3, "7")).isEmpty();
        assertThat(dispatcher.dispatch(node, "查询用户42", 3, null).pendingCall()).isNull();
        verify(callback, never()).call(anyString());

        when(callback.call(prepared.pendingCall().arguments())).thenReturn("结果");
        assertThat(dispatcher.executeConfirmed(prepared.pendingCall())).isEqualTo("结果");
        verify(llm, times(1)).chat(any(ChatRequest.class));
        verify(callback, times(1)).call(prepared.pendingCall().arguments());
    }

    @Test
    void confirmedUnavailableAndFailedToolsReportFailureAndPreserveExactJson() {
        var callback = register("leave", false, "rag", accountSchema);
        McpToolDispatcher dispatcher = dispatcher(callback);
        String exact = "{ \"userId\" : 7 }";
        when(callback.call(exact)).thenThrow(new IllegalArgumentException("offline"));

        assertThatThrownBy(() -> dispatcher.executeConfirmed(new ConfirmCall("gone", "离开", exact)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("不可用");
        assertThatThrownBy(() -> dispatcher.executeConfirmed(new ConfirmCall("leave", "离开", exact)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("执行失败");
        verify(callback).call(exact);
        verifyNoInteractions(llm);
    }

    private IntentNode node(String name, int confirm) {
        return IntentNode.builder().kind(IntentKind.MCP).mcpToolId(name).name("申请").requireConfirm(confirm).build();
    }

    private SyncMcpToolCallback register(String name, Boolean readOnly, String clientName, String schema) {
        var connection = McpConnectionInfo.builder().clientInfo(new McpSchema.Implementation(clientName, "1"))
                .clientCapabilities(McpSchema.ClientCapabilities.builder().build()).build();
        var hint = readOnly == null ? null : new McpSchema.ToolAnnotations(null, readOnly, null, null, null, null);
        var tool = McpSchema.Tool.builder().name(name).description("只读查询").annotations(hint).build();
        String canonical = declarations.prefixedToolName(connection, tool);
        var callback = mock(SyncMcpToolCallback.class);
        when(callback.getOriginalToolName()).thenReturn(name);
        when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder()
                .name(canonical).description(tool.description()).inputSchema(schema).build());
        return callback;
    }

    @SuppressWarnings("unchecked")
    private McpToolDispatcher dispatcher(ToolCallback... callbacks) {
        ObjectProvider<ToolCallbackProvider> providers = mock(ObjectProvider.class);
        when(providers.orderedStream()).thenAnswer(call -> Stream.of(ToolCallbackProvider.from(callbacks)));
        ObjectProvider<LLMService> llms = mock(ObjectProvider.class);
        when(llms.getIfAvailable()).thenReturn(llm);
        return new McpToolDispatcher(providers, llms, declarations, classifier);
    }
}
