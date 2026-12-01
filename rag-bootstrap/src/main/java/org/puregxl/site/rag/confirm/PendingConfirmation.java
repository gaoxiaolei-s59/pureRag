package org.puregxl.site.rag.confirm;

import org.puregxl.site.infra.framework.convention.ChatMessage;

import java.util.List;

/** 暂停时保存的服务端快照，供后续请求恢复原轮次的检索结果和工具调用。 */
public record PendingConfirmation(String messageId, String conversationId, String question,
                                  boolean deepThinking, List<ChatMessage> history, String kbContext,
                                  String mcpContext, List<ConfirmCall> calls) {
}
