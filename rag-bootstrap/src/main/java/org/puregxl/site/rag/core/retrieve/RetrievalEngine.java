package org.puregxl.site.rag.core.retrieve;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.rag.confirm.ConfirmCall;
import org.puregxl.site.rag.core.intent.NodeScore;
import org.puregxl.site.rag.core.intent.NodeScoreFilters;
import org.puregxl.site.rag.core.intent.SubQuestionIntent;
import org.puregxl.site.rag.core.retrieve.mcp.McpToolDispatcher;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;


/**
 * 检索引擎
 * 负责协调多通道检索（知识库）和 MCP（模型控制协议）工具的调用，并对检索结果进行重排序和格式化，最终生成用于 LLM 的上下文
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RetrievalEngine implements RetrievalService{

    private final MultiChannelRetrievalEngine multiChannelRetrievalEngine;
    private final Executor retrievalBuildExecutor;
    private final NodeScoreFilters nodeScoreFilters;
    private final McpToolDispatcher mcpToolDispatcher;

    /**
     * 检索方法：根据子问题意图列表执行检索，整合知识库和MCP工具的结果
     */
    @Override
    public RetrievalContext retrieval(List<SubQuestionIntent> subIntents, int defaultTopK, String currentUserId) {
        List<SubQuestionIntent> safeSubIntents = CollUtil.isEmpty(subIntents) ? List.of() : subIntents;
        List<CompletableFuture<SubQuestionContext>> tasks = safeSubIntents.stream()
                .map(subIntent -> CompletableFuture.supplyAsync(
                        () -> {
                            try {
                                return buildSubQuestionContext(subIntent, defaultTopK, currentUserId);
                            } catch (Exception e) {
                                log.error("子问题上下文构建失败，降级为空上下文，question：{}", subIntent.getSubQuestion(), e);
                                return new SubQuestionContext(subIntent.getSubQuestion(), "", "", Map.of(), List.of(), List.of());
                            }
                        },
                        retrievalBuildExecutor
                ))
                .toList();

        List<SubQuestionContext> contexts = tasks.stream()
                .map(CompletableFuture::join)
                .toList();

        String kbContext = contexts.stream()
                .map(SubQuestionContext::kbContext)
                .filter(StrUtil::isNotBlank)
                .reduce((left, right) -> left + "\n\n" + right)
                .orElse("");

        String mcpContext = contexts.stream()
                .map(SubQuestionContext::mcpContext)
                .filter(StrUtil::isNotBlank)
                .reduce((left, right) -> left + "\n\n" + right)
                .orElse("");

        Map<String, List<RetrievedChunk>> intentChunks = new LinkedHashMap<>();
        contexts.stream()
                .map(SubQuestionContext::intentChunks)
                .filter(Objects::nonNull)
                .forEach(group -> group.forEach((intentId, hits) ->
                        intentChunks.computeIfAbsent(intentId, ignored -> new ArrayList<>()).addAll(hits)));

        List<RetrievedChunk> retrievedChunks = contexts.stream()
                .map(SubQuestionContext::retrievedChunks)
                .filter(Objects::nonNull)
                .flatMap(List::stream)
                .filter(Objects::nonNull)
                .toList();

        return RetrievalContext.builder()
                .kbContext(kbContext)
                .mcpContext(mcpContext)
                .intentChunks(intentChunks)
                .pendingCalls(contexts.stream().flatMap(context -> context.pendingCalls().stream()).toList())
                .retrievedChunks(retrievedChunks)
                .build();
    }


    /**
     * 构建SubQuestionContext
     * @param subIntent
     * @param TopK
     * @return
     */
    private SubQuestionContext buildSubQuestionContext(SubQuestionIntent subIntent, int TopK, String currentUserId) {
        if (subIntent == null || StrUtil.isBlank(subIntent.getSubQuestion())) {
            return new SubQuestionContext("", "", "", Map.of(), List.of(), List.of());
        }
        List<NodeScore> nodeScores = CollUtil.isEmpty(subIntent.getNodeScores()) ? List.of() : subIntent.getNodeScores();

        List<NodeScore> mcp = nodeScoreFilters.mcp(nodeScores);

        List<RetrievedChunk> search = multiChannelRetrievalEngine.search(subIntent, TopK);

        List<ConfirmCall> pendingCalls = new ArrayList<>();
        String mcpContext = CollUtil.isEmpty(mcp) ? "" : executeMcpAndMerge(subIntent.getSubQuestion(), mcp, TopK, currentUserId, pendingCalls);

        String kbContext = buildKbContext(subIntent.getSubQuestion(), search);

        Map<String, List<RetrievedChunk>> byIntent = new LinkedHashMap<>();
        for (var chunk : search) {
            for (var intentId : chunk.getIntentIds()) {
                byIntent.computeIfAbsent(intentId, ignored -> new ArrayList<>()).add(chunk);
            }
        }
        return new SubQuestionContext(subIntent.getSubQuestion(), kbContext, mcpContext, byIntent, search, pendingCalls);
    }

    /**
     * 调用MCP工具
     * @param subQuestion
     * @param mcp
     * @return
     */
    private String executeMcpAndMerge(String subQuestion, List<NodeScore> mcp, int defaultTopK,
                                      String currentUserId, List<ConfirmCall> pendingCalls) {
        List<McpToolResult> toolResults = new ArrayList<>();
        for (NodeScore score : mcp) {
            var node = score.getIntentNode();
            int topK = normalizeToolTopK(node.getTopK(), defaultTopK);
            var outcome = mcpToolDispatcher.dispatch(node, subQuestion, topK, currentUserId);
            if (outcome.pendingCall() != null) {
                pendingCalls.add(outcome.pendingCall());
            } else if (StrUtil.isNotBlank(outcome.result())) {
                toolResults.add(new McpToolResult(node.getMcpToolId(), outcome.result().trim()));
            }
        }

        if (CollUtil.isEmpty(toolResults)) {
            return "";
        }

        StringBuilder builder = new StringBuilder();
        builder.append("子问题：").append(subQuestion.trim());
        builder.append("\nMCP 工具调用结果：");
        int displayIndex = 1;
        for (McpToolResult toolResult : toolResults) {
            builder.append("\n").append(displayIndex++).append(". 工具：").append(toolResult.toolName());
            builder.append("\n结果：").append(toolResult.result());
        }
        return builder.toString();
    }

    private int normalizeToolTopK(Integer nodeTopK, int defaultTopK) {
        if (nodeTopK != null && nodeTopK > 0) {
            return nodeTopK;
        }
        return defaultTopK > 0 ? defaultTopK : 3;
    }

    /**
     * 构建单个子问题的 KB 文本上下文。
     * <p>
     * 多通道检索引擎返回的 Chunk 已经经过通道合并、去重和 rerank，
     * 到这里就是最终准备喂给大模型的知识片段，因此只保留稳定、简洁的 Prompt 格式。
     */
    private String buildKbContext(String question, List<RetrievedChunk> retrievedChunks) {
        if (StrUtil.isBlank(question) || CollUtil.isEmpty(retrievedChunks)) {
            return "";
        }

        StringBuilder builder = new StringBuilder();
        builder.append("子问题：").append(question.trim());
        builder.append("\n知识库检索结果：");
        int displayIndex = 1;
        for (RetrievedChunk retrievedChunk : retrievedChunks) {
            if (retrievedChunk == null || StrUtil.isBlank(retrievedChunk.getText())) {
                continue;
            }
            builder.append("\n").append(displayIndex++).append(". ");
            if (StrUtil.isNotBlank(retrievedChunk.getDocName())) {
                builder.append('【').append(retrievedChunk.getDocName());
                if (retrievedChunk.getChunkIndex() != null) {
                    builder.append(" #").append(retrievedChunk.getChunkIndex());
                }
                builder.append("】");
            }
            builder.append(retrievedChunk.getText().trim());
        }
        return displayIndex > 1 ? builder.toString() : "";
    }

    private record SubQuestionContext(String question,
                                      String kbContext,
                                      String mcpContext,
                                      Map<String, List<RetrievedChunk>> intentChunks,
                                      List<RetrievedChunk> retrievedChunks,
                                      List<ConfirmCall> pendingCalls) {
    }

    private record McpToolResult(String toolName, String result) {
    }
}
