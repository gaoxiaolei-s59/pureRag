package org.puregxl.site.rag.service.impl;

import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import lombok.RequiredArgsConstructor;
import org.puregxl.site.framework.exception.ClientException;
import org.puregxl.site.framework.web.SseEmitterSender;
import org.puregxl.site.infra.chat.StreamCallback;
import org.puregxl.site.infra.chat.StreamCancellationHandle;
import org.puregxl.site.infra.framework.convention.ChatMessage;
import org.puregxl.site.rag.confirm.ConfirmCall;
import org.puregxl.site.rag.confirm.ConfirmationCard;
import org.puregxl.site.rag.confirm.ConfirmationStore;
import org.puregxl.site.rag.confirm.PendingConfirmation;
import org.puregxl.site.rag.core.retrieve.mcp.McpToolDispatcher;
import org.puregxl.site.rag.pipeline.ChatPipeLine;
import org.puregxl.site.rag.pipeline.StreamChatContext;
import org.puregxl.site.rag.service.MemoryService;
import org.puregxl.site.rag.service.RagChatService;
import org.puregxl.site.rag.service.handler.StreamTaskManager;
import org.puregxl.site.user.context.UserContext;
import org.puregxl.site.user.context.UserInfoDTO;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

@Service
@RequiredArgsConstructor
public class RagChatServiceImpl implements RagChatService {

    private final ChatPipeLine chatPipeLine;
    private final MemoryService memoryService;
    private final StreamTaskManager streamTaskManager;
    private final ConfirmationStore confirmations;
    private final McpToolDispatcher tools;

    /**
     * 发起一次 SSE 流式问答。
     * 主线程负责注册 taskId 与分布式取消上下文，真正的内容拼接和持久化在回调里完成。
     */
    @Override
    public void streamChat(String userQuestion, String conversationId, Boolean deepThinking, SseEmitter emitter) {
        if (StrUtil.isBlank(userQuestion)) {
            throw new ClientException("用户问题不能为空");
        }

        String userId = currentUserId();
        if (StrUtil.isAllNotBlank(userId, conversationId) && confirmations.find(userId, conversationId) != null) {
            throw new ClientException("请先处理当前会话的工具确认");
        }
        runStream(userQuestion.trim(), conversationId, userId, Boolean.TRUE.equals(deepThinking), emitter,
                chatPipeLine::execute);
    }

    @Override
    public ConfirmationCard pendingConfirmation(String conversationId) {
        return confirmations.find(currentUserId(), conversationId);
    }

    /** 原子领取用户看到的快照，刷新、重复点击或并发请求都不能重复执行工具。 */
    @Override
    public void confirm(String conversationId, String messageId, boolean approved, SseEmitter emitter) {
        String userId = currentUserId();
        PendingConfirmation pending = confirmations.claim(userId, conversationId, messageId);
        runStream(pending.question(), conversationId, userId, pending.deepThinking(), emitter, context -> {
            if (!approved) {
                context.getCallback().onContent("已拒绝本次待确认的工具调用。");
                context.getCallback().onComplete();
                return null;
            }
            StringBuilder results = new StringBuilder();
            int completed = 0;
            for (ConfirmCall call : pending.calls()) {
                if (streamTaskManager.markCancelledIfRequested(context.getTaskId())) {
                    return null;
                }
                try {
                    String result = tools.executeConfirmed(call);
                    results.append("工具：").append(call.name()).append("\n结果：").append(result).append("\n");
                    completed++;
                } catch (RuntimeException ex) {
                    // 远程调用可能已发生副作用。停止执行后续工具，也不自动重试。
                    context.getCallback().onContent("已收到 " + completed + " 项工具调用的结果。工具「"
                            + call.displayName() + "」的执行结果无法确认，请核对业务记录。后续待确认工具已停止。");
                    context.getCallback().onComplete();
                    return null;
                }
            }
            return chatPipeLine.answerAfterConfirmation(context, pending, results.toString());
        });
    }

    /** 初次提问和确认续跑共用 SSE 生命周期，只有产生回答的回调才保存本轮问答。 */
    private void runStream(String question, String conversationId, String userId, boolean deepThinking,
                           SseEmitter emitter, Function<StreamChatContext, StreamCancellationHandle> action) {
        String taskId = IdUtil.fastSimpleUUID();
        SseEmitterSender sender = new SseEmitterSender(emitter);
        AtomicBoolean finished = new AtomicBoolean(false);
        sender.sendEvent("task", taskId);
        StreamChatContext context = StreamChatContext.builder()
                .question(question).conversationId(conversationId).taskId(taskId)
                .deepThinking(deepThinking).userId(userId)
                .callback(buildSseCallback(taskId, conversationId, userId, question, sender, finished))
                .build();
        try {
            StreamCancellationHandle handle = action.apply(context);
            PendingConfirmation pending = context.getPendingConfirmation();
            if (pending != null) {
                if (!streamTaskManager.markCancelledIfRequested(taskId)) {
                    confirmations.save(userId, pending);
                    if (streamTaskManager.markCompleted(taskId)) {
                        sender.sendEvent("confirm", ConfirmationCard.from(pending));
                        sender.complete();
                    } else {
                        confirmations.claim(userId, conversationId, pending.messageId());
                    }
                }
                streamTaskManager.unregister(taskId);
            } else if (!finished.get() && handle != null) {
                streamTaskManager.bindHandle(taskId, handle);
            }
        } catch (Exception ex) {
            context.getCallback().onError(ex);
        }
    }

    /**
     * 停止任务。
     * 分布式场景下不再直接操作本机内存句柄，而是通过任务管理器写共享取消标记并广播。
     */
    @Override
    public void stopTask(String taskId) {
        if (StrUtil.isBlank(taskId)) {
            return;
        }
        streamTaskManager.cancel(taskId);
    }

    /**
     * 构建 SSE 流式回调。
     * <p>
     * 这里同时承担“完整回答拼接”的职责：onContent/onThinking 只向前端推送增量，
     * onComplete 时再把本轮用户问题和助手完整回复写入对话记忆表。
     */
    private StreamCallback buildSseCallback(String taskId,
                                            String conversationId,
                                            String userId,
                                            String userQuestion,
                                            SseEmitterSender sender,
                                            AtomicBoolean finished) {
        StringBuilder answerBuilder = new StringBuilder();
        StringBuilder thinkingBuilder = new StringBuilder();
        long startTimeMillis = System.currentTimeMillis();
        streamTaskManager.register(taskId, sender, () -> {
            finished.set(true);
            saveMemoryAfterComplete(conversationId, userId, userQuestion, answerBuilder, thinkingBuilder, startTimeMillis);
        });
        return new StreamCallback() {
            @Override
            public void onContent(String content) {
                if (streamTaskManager.markCancelledIfRequested(taskId)) {
                    finished.set(true);
                    return;
                }
                if (content != null) {
                    answerBuilder.append(content);
                }
                sender.sendEvent("message", content);
            }

            @Override
            public void onThinking(String content) {
                if (streamTaskManager.markCancelledIfRequested(taskId)) {
                    finished.set(true);
                    return;
                }
                if (content != null) {
                    thinkingBuilder.append(content);
                }
                sender.sendEvent("thinking", content);
            }

            @Override
            public void onComplete() {
                if (streamTaskManager.markCancelledIfRequested(taskId)) {
                    finished.set(true);
                    streamTaskManager.unregister(taskId);
                    return;
                }
                if (!streamTaskManager.markCompleted(taskId)) {
                    finished.set(true);
                    streamTaskManager.unregister(taskId);
                    return;
                }
                finished.set(true);
                saveMemoryAfterComplete(conversationId, userId, userQuestion, answerBuilder, thinkingBuilder, startTimeMillis);
                sender.sendEvent("done", taskId);
                sender.complete();
                streamTaskManager.unregister(taskId);
            }

            @Override
            public void onError(Throwable error) {
                if (streamTaskManager.markCancelledIfRequested(taskId)) {
                    finished.set(true);
                    streamTaskManager.unregister(taskId);
                    return;
                }
                if (!streamTaskManager.markFailed(taskId)) {
                    finished.set(true);
                    streamTaskManager.unregister(taskId);
                    return;
                }
                finished.set(true);
                sender.sendEvent("error", error == null ? "未知错误" : error.getMessage());
                sender.fail(error);
                streamTaskManager.unregister(taskId);
            }
        };
    }

    /**
     * 流式输出结束或取消后保存本轮对话。
     * 如果回答内容为空则不落记忆，避免写入空助手消息。
     */
    private void saveMemoryAfterComplete(String conversationId,
                                         String userId,
                                         String userQuestion,
                                         StringBuilder answerBuilder,
                                         StringBuilder thinkingBuilder,
                                         long startTimeMillis) {
        String answer = answerBuilder.toString();
        if (StrUtil.isBlank(answer)) {
            return;
        }
        String thinkingContent = thinkingBuilder.isEmpty() ? null : thinkingBuilder.toString();
        Integer thinkingDuration = thinkingBuilder.isEmpty()
                ? null
                : Math.toIntExact(Math.max(1L, (System.currentTimeMillis() - startTimeMillis) / 1000L));
        memoryService.saveConversationTurn(
                userId,
                conversationId,
                ChatMessage.user(userQuestion),
                ChatMessage.assistant(answer, thinkingContent, thinkingDuration));
    }

    private String currentUserId() {
        UserInfoDTO userContext = UserContext.getUserContext();
        return userContext == null ? null : userContext.getUserId();
    }
}
