package org.puregxl.site.rag.core.retrieve.mcp;

import cn.hutool.core.util.StrUtil;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import lombok.extern.slf4j.Slf4j;
import org.puregxl.site.infra.chat.LLMService;
import org.puregxl.site.infra.framework.convention.ChatMessage;
import org.puregxl.site.infra.framework.convention.ChatRequest;
import org.puregxl.site.infra.util.LLMResponseCleaner;
import org.puregxl.site.rag.confirm.ConfirmCall;
import org.puregxl.site.rag.core.intent.IntentClassifier;
import org.puregxl.site.rag.core.intent.IntentNode;
import org.springframework.ai.mcp.SyncMcpToolCallback;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * MCP 工具调度器。
 * <p>
 * 这里隔离 Spring AI MCP Client 的 ToolCallback 细节，检索主流程只需要传入工具名、
 * 子问题和 TopK。参数构建优先基于 MCP 工具声明的 inputSchema 做稳定映射，避免把协议对象泄漏到
 * RetrievalEngine 中。
 */
@Slf4j
@Service
public class McpToolDispatcher {

    private static final double PARAM_EXTRACT_TEMPERATURE = 0.0D;

    private final ObjectProvider<ToolCallbackProvider> toolCallbackProviders;
    private final ObjectProvider<LLMService> llmServiceProvider;
    private final McpToolDeclarations declarations;
    private final IntentClassifier intentClassifier;
    private final Gson gson = new Gson();

    public McpToolDispatcher(ObjectProvider<ToolCallbackProvider> toolCallbackProviders,
                             ObjectProvider<LLMService> llmServiceProvider,
                             McpToolDeclarations declarations,
                             IntentClassifier intentClassifier) {
        this.toolCallbackProviders = toolCallbackProviders;
        this.llmServiceProvider = llmServiceProvider;
        this.declarations = declarations;
        this.intentClassifier = intentClassifier;
    }

    /**
     * 根据 MCP 工具名调用对应 ToolCallback。
     * <p>
     * Spring AI MCP Client 会把远端 MCP Server 的工具转换为 ToolCallback；本方法只负责查找工具、
     * 构建 JSON 参数和异常降级。单个工具失败时返回空字符串，避免拖垮整次 RAG 问答。
     */
    public String call(IntentNode intentNode, String subQuestion, Integer topK) {
        return call(intentNode, subQuestion, topK, null);
    }

    public String call(IntentNode intentNode, String subQuestion, Integer topK, String currentUserId) {
        return dispatch(intentNode, subQuestion, topK, currentUserId).result();
    }

    public String call(String toolName, String subQuestion, Integer topK) {
        return call(toolName, subQuestion, topK, null);
    }

    /** 按名称直调时也检查意图树中的确认开关，无法返回确认卡的调用方只会得到空结果。 */
    public String call(String toolName, String subQuestion, Integer topK, String currentUserId) {
        Optional<ToolCallback> callback = findToolCallback(toolName);
        if (callback.isEmpty() || !declarations.isReadOnly(callback.get())) {
            return "";
        }
        String canonical = callback.get().getToolDefinition().name();
        String original = ((SyncMcpToolCallback) callback.get()).getOriginalToolName();
        boolean protectedNode = intentClassifier.queryIntentNodes().stream()
                .filter(IntentNode::isMCP)
                .filter(node -> Integer.valueOf(1).equals(node.getRequireConfirm()))
                .anyMatch(node -> canonical.equals(StrUtil.trim(node.getMcpToolId()))
                        || original.equals(StrUtil.trim(node.getMcpToolId())));
        if (protectedNode) {
            return "";
        }
        IntentNode node = IntentNode.builder().mcpToolId(canonical).build();
        return dispatch(callback.get(), node, subQuestion, topK, currentUserId).result();
    }

    /** 提取一次参数；只读调用直接执行，其余调用返回包含最终账户参数的待确认快照。 */
    public DispatchResult dispatch(IntentNode node, String subQuestion, Integer topK, String currentUserId) {
        if (node == null || StrUtil.isBlank(subQuestion)) {
            return new DispatchResult("", null);
        }
        return findToolCallback(node.getMcpToolId())
                .map(callback -> dispatch(callback, node, subQuestion, topK, currentUserId))
                .orElse(new DispatchResult("", null));
    }

    private DispatchResult dispatch(ToolCallback callback, IntentNode node, String subQuestion,
                                    Integer topK, String currentUserId) {
        ToolDefinition definition = callback.getToolDefinition();
        if (StrUtil.isBlank(subQuestion) || (hasSchemaProperty(definition.inputSchema(), "userId")
                && parsePositiveLong(currentUserId).isEmpty())) {
            return new DispatchResult("", null);
        }
        String arguments = gson.toJson(buildArguments(definition.name(), definition, subQuestion.trim(), topK,
                node.getParamPromptTemplate(), currentUserId));
        if (Integer.valueOf(1).equals(node.getRequireConfirm()) || !declarations.isReadOnly(callback)) {
            return new DispatchResult("", new ConfirmCall(definition.name(),
                    StrUtil.blankToDefault(node.getName(), node.getMcpToolId()), arguments));
        }
        try {
            return new DispatchResult(StrUtil.blankToDefault(callback.call(arguments), ""), null);
        } catch (Exception ex) {
            log.error("MCP 工具调用失败，toolName：{}", definition.name(), ex);
            return new DispatchResult("", null);
        }
    }

    /** 调用已经由服务端核销、绑定用户的确认快照。严格匹配保存的回调名并原样传递参数。 */
    public String executeConfirmed(ConfirmCall call) {
        ToolCallback callback = registeredCallbacks().stream()
                .filter(candidate -> candidate.getToolDefinition().name().equals(call.name()))
                .findFirst().orElseThrow(() -> new IllegalStateException("待确认的 MCP 工具已不可用：" + call.name()));
        try {
            return callback.call(call.arguments());
        } catch (Exception ex) {
            throw new IllegalStateException("MCP 工具执行失败：" + call.name(), ex);
        }
    }

    public record DispatchResult(String result, ConfirmCall pendingCall) {
    }

    /** 优先精确匹配 Spring 分配的名称；原名只在对应唯一连接时作为别名使用。 */
    private Optional<ToolCallback> findToolCallback(String requestedName) {
        if (StrUtil.isBlank(requestedName)) {
            return Optional.empty();
        }
        String name = requestedName.trim();
        List<ToolCallback> callbacks = registeredCallbacks();
        Optional<ToolCallback> exact = callbacks.stream()
                .filter(callback -> name.equals(callback.getToolDefinition().name())).findFirst();
        if (exact.isPresent()) {
            return exact;
        }
        List<ToolCallback> aliases = callbacks.stream()
                .filter(callback -> callback instanceof SyncMcpToolCallback mcp && name.equals(mcp.getOriginalToolName()))
                .toList();
        return aliases.size() == 1 ? Optional.of(aliases.get(0)) : Optional.empty();
    }

    private List<ToolCallback> registeredCallbacks() {
        return toolCallbackProviders.orderedStream()
                .filter(Objects::nonNull)
                .flatMap(provider -> Arrays.stream(safeToolCallbacks(provider)))
                .filter(Objects::nonNull)
                .filter(callback -> callback.getToolDefinition() != null)
                .toList();
    }

    private ToolCallback[] safeToolCallbacks(ToolCallbackProvider provider) {
        try {
            ToolCallback[] callbacks = provider.getToolCallbacks();
            return callbacks == null ? new ToolCallback[0] : callbacks;
        } catch (Exception ex) {
            log.error("读取 MCP ToolCallback 列表失败，跳过当前 provider", ex);
            return new ToolCallback[0];
        }
    }

    private Map<String, Object> buildArguments(String toolName,
                                               ToolDefinition toolDefinition,
                                               String subQuestion,
                                               Integer topK,
                                               String paramPromptTemplate,
                                               String currentUserId) {
        String inputSchema = toolDefinition == null ? "" : StrUtil.blankToDefault(toolDefinition.inputSchema(), "");
        Map<String, Object> llmArguments = new LinkedHashMap<>(
                extractArgumentsWithLlm(toolName, toolDefinition, inputSchema, subQuestion, topK, paramPromptTemplate)
        );
        if (!llmArguments.isEmpty()) {
            injectContextUserId(inputSchema, llmArguments, currentUserId);
            return llmArguments;
        }

        Map<String, Object> arguments = new LinkedHashMap<>();

        // 常见 RAG 工具参数：query/question 承载子问题，topK 使用意图节点配置或检索默认值。
        if (hasSchemaProperty(inputSchema, "query")) {
            arguments.put("query", subQuestion);
        }
        if (hasSchemaProperty(inputSchema, "question")) {
            arguments.put("question", subQuestion);
        }
        if (hasSchemaProperty(inputSchema, "topK")) {
            arguments.put("topK", normalizeTopK(topK));
        }

        // 身份字段只从当前登录账号注入，问题中的数字和模型产出都不能指定操作账户。
        injectContextUserId(inputSchema, arguments, currentUserId);
        if (arguments.isEmpty() && StrUtil.isBlank(inputSchema)) {
            arguments.put("question", subQuestion);
        }
        return arguments;
    }

    private void injectContextUserId(String inputSchema, Map<String, Object> arguments, String currentUserId) {
        if (!hasSchemaProperty(inputSchema, "userId")) {
            return;
        }
        parsePositiveLong(currentUserId).ifPresent(userId -> arguments.put("userId", userId));
    }

    private Map<String, Object> extractArgumentsWithLlm(String toolName,
                                                        ToolDefinition toolDefinition,
                                                        String inputSchema,
                                                        String subQuestion,
                                                        Integer topK,
                                                        String paramPromptTemplate) {
        LLMService llmService = llmServiceProvider.getIfAvailable();
        if (llmService == null || !shouldUseLlmExtraction(inputSchema, paramPromptTemplate)) {
            return Map.of();
        }

        try {
            String response = llmService.chat(ChatRequest.builder()
                    .messages(List.of(ChatMessage.user(buildParamExtractPrompt(
                            toolName,
                            toolDefinition,
                            inputSchema,
                            subQuestion,
                            normalizeTopK(topK),
                            paramPromptTemplate
                    ))))
                    .temperature(PARAM_EXTRACT_TEMPERATURE)
                    .build());
            return parseLlmArguments(response, inputSchema);
        } catch (Exception ex) {
            log.warn("MCP 参数抽取失败，回退规则参数构建，toolName：{}", toolName, ex);
            return Map.of();
        }
    }

    private boolean shouldUseLlmExtraction(String inputSchema, String paramPromptTemplate) {
        return StrUtil.isNotBlank(paramPromptTemplate) || schemaProperties(inputSchema).stream()
                .anyMatch(property -> !Set.of("query", "question", "topK").contains(property));
    }

    private String buildParamExtractPrompt(String toolName,
                                           ToolDefinition toolDefinition,
                                           String inputSchema,
                                           String subQuestion,
                                           Integer topK,
                                           String paramPromptTemplate) {
        String template = StrUtil.blankToDefault(paramPromptTemplate, """
                请从用户问题中抽取 MCP 工具调用参数，只返回 JSON 对象，不要解释，不要 Markdown。
                如果无法确定某个可选参数，可以省略该字段；如果无法确定必填参数，返回空 JSON：{}。
                """);
        return """
                %s

                工具名称：%s
                工具描述：%s
                工具参数 JSON Schema：%s
                用户问题：%s
                默认 topK：%s
                """.formatted(
                template.trim(),
                toolName,
                toolDefinition == null ? "" : StrUtil.blankToDefault(toolDefinition.description(), ""),
                StrUtil.blankToDefault(inputSchema, "{}"),
                subQuestion,
                topK
        );
    }

    private Map<String, Object> parseLlmArguments(String response, String inputSchema) {
        String cleaned = LLMResponseCleaner.stripMarkdownCodeFence(response);
        if (StrUtil.isBlank(cleaned)) {
            return Map.of();
        }

        JsonElement jsonElement = JsonParser.parseString(cleaned);
        if (!jsonElement.isJsonObject()) {
            return Map.of();
        }

        Set<String> allowedProperties = schemaProperties(inputSchema);
        JsonObject jsonObject = jsonElement.getAsJsonObject();
        Map<String, Object> arguments = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : jsonObject.entrySet()) {
            if (allowedProperties.contains(entry.getKey())) {
                arguments.put(entry.getKey(), toJavaValue(entry.getValue()));
            }
        }
        return arguments;
    }

    private Object toJavaValue(JsonElement jsonElement) {
        if (jsonElement == null || jsonElement.isJsonNull()) {
            return null;
        }
        if (!jsonElement.isJsonPrimitive()) {
            return gson.fromJson(jsonElement, Object.class);
        }

        JsonPrimitive primitive = jsonElement.getAsJsonPrimitive();
        if (primitive.isBoolean()) {
            return primitive.getAsBoolean();
        }
        if (primitive.isString()) {
            return primitive.getAsString();
        }
        if (!primitive.isNumber()) {
            return gson.fromJson(jsonElement, Object.class);
        }

        BigDecimal number = primitive.getAsBigDecimal();
        BigDecimal stripped = number.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            return stripped.longValueExact();
        }
        return number.doubleValue();
    }

    private Set<String> schemaProperties(String inputSchema) {
        if (StrUtil.isBlank(inputSchema)) {
            return Set.of();
        }
        try {
            JsonObject schema = JsonParser.parseString(inputSchema).getAsJsonObject();
            JsonObject properties = schema.getAsJsonObject("properties");
            return properties == null ? Set.of() : new LinkedHashSet<>(properties.keySet());
        } catch (Exception ex) {
            return Set.of();
        }
    }

    private boolean hasSchemaProperty(String inputSchema, String propertyName) {
        return schemaProperties(inputSchema).contains(propertyName);
    }

    private Integer normalizeTopK(Integer topK) {
        if (topK == null || topK <= 0) {
            return 3;
        }
        return Math.min(topK, 10);
    }

    private Optional<Long> parsePositiveLong(String text) {
        if (StrUtil.isBlank(text)) {
            return Optional.empty();
        }
        try {
            long value = Long.parseLong(text.trim());
            return value > 0 ? Optional.of(value) : Optional.empty();
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }
}
