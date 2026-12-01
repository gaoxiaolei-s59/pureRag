package org.puregxl.site.rag.confirm;

import java.util.List;

/** 客户端可展示的确认信息。历史消息和检索上下文仅保存在服务端。 */
public record ConfirmationCard(String messageId, String conversationId, String question, List<ConfirmCall> calls) {

    public static ConfirmationCard from(PendingConfirmation pending) {
        return new ConfirmationCard(pending.messageId(), pending.conversationId(), pending.question(), pending.calls());
    }
}
