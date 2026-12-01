package org.puregxl.site.rag.service;

import org.puregxl.site.rag.confirm.ConfirmationCard;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

public interface RagChatService {
    void streamChat(String userQuestion, String conversationId, Boolean deepThinking, SseEmitter emitter);

    ConfirmationCard pendingConfirmation(String conversationId);

    void confirm(String conversationId, String messageId, boolean approved, SseEmitter emitter);

    void stopTask(String taskId);
}
