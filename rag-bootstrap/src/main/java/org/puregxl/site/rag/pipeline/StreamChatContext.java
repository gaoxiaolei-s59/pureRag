package org.puregxl.site.rag.pipeline;

import lombok.Builder;
import lombok.Data;
import lombok.Setter;
import org.puregxl.site.infra.chat.StreamCallback;
import org.puregxl.site.infra.framework.convention.ChatMessage;
import org.puregxl.site.rag.core.intent.SubQuestionIntent;
import org.puregxl.site.rag.confirm.PendingConfirmation;
import org.puregxl.site.rag.core.rewrite.RewriteResult;

import java.util.List;

@Data
@Builder
public class StreamChatContext {
    private final String question;
    private final String conversationId;
    private final String taskId;
    private final boolean deepThinking;
    private final String userId;
    private final StreamCallback callback;


    @Setter
    private List<ChatMessage> history;

    /** 仅在命中需要确认的工具时设置，交给 SSE 层保存并结束本次连接。 */
    private PendingConfirmation pendingConfirmation;

    @Setter
    private RewriteResult rewriteResult;


    @Setter
    private List<SubQuestionIntent> subIntents;
}
