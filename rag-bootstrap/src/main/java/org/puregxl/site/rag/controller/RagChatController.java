package org.puregxl.site.rag.controller;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.puregxl.site.rag.confirm.ConfirmationCard;
import org.springframework.web.bind.annotation.RequestBody;
import lombok.extern.slf4j.Slf4j;
import org.puregxl.site.rag.Idempotent.IdempotentSubmit;
import org.puregxl.site.rag.config.RAGDefaultProperties;
import org.puregxl.site.rag.service.RagChatService;
import org.puregxl.site.framework.convention.Result;
import org.puregxl.site.framework.web.Results;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@Slf4j
@RequiredArgsConstructor
public class RagChatController {


    private final RagChatService ragChatService;

    private final RAGDefaultProperties ragDefaultProperties;

    /**
     * rag检索主入口
     * @return
     */
    @IdempotentSubmit(key = "'rag-chat:' + #userQuestion + ':' + #conversationId + ':' + #deepThinking")
    @GetMapping(value = "/rag/v1/chat", produces = "text/event-stream;charset=UTF-8")
    public SseEmitter chat(@RequestParam("userQuestion") String userQuestion,
                           @RequestParam(value = "conversationId", required = false) String conversationId,
                           @RequestParam(value = "deepThinking", required = false, defaultValue = "false") Boolean deepThinking) {
        SseEmitter emitter = new SseEmitter(ragDefaultProperties.getSseTimeoutMs());
        ragChatService.streamChat(userQuestion, conversationId, deepThinking, emitter);
        return emitter;
    }


    @GetMapping("/rag/v1/chat/confirm/pending")
    public Result<ConfirmationCard> pending(@RequestParam String conversationId) {
        return Results.success(ragChatService.pendingConfirmation(conversationId));
    }

    /** 客户端只提交决策；账号来自登录上下文，工具和参数来自服务端冻结的快照。 */
    @PostMapping(value = "/rag/v1/chat/confirm", produces = "text/event-stream;charset=UTF-8")
    public SseEmitter confirm(@RequestBody @Valid ConfirmRequest request) {
        SseEmitter emitter = new SseEmitter(ragDefaultProperties.getSseTimeoutMs());
        ragChatService.confirm(request.conversationId(), request.messageId(), request.approved(), emitter);
        return emitter;
    }

    public record ConfirmRequest(@NotBlank String conversationId, @NotBlank String messageId,
                                 @NotNull Boolean approved) {}

    /**
     * 停止大模型调用
     * @param taskId
     * @return
     */
    @IdempotentSubmit(key = "#taskId")
    @PostMapping(value = "/rag/v1/stop")
    public Result<Void> stop(@RequestParam("taskId") String taskId) {
        ragChatService.stopTask(taskId);
        return Results.success();
    }


}
