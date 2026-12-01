package org.puregxl.site.rag.service.impl;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.puregxl.site.rag.confirm.ConfirmCall;
import org.puregxl.site.rag.confirm.ConfirmationStore;
import org.puregxl.site.rag.confirm.PendingConfirmation;
import org.puregxl.site.rag.core.retrieve.mcp.McpToolDispatcher;
import org.puregxl.site.infra.framework.convention.ChatMessage;
import org.puregxl.site.user.context.UserContext;
import org.puregxl.site.user.context.UserInfoDTO;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.puregxl.site.infra.chat.StreamCancellationHandle;
import org.puregxl.site.rag.pipeline.ChatPipeLine;
import org.puregxl.site.rag.pipeline.StreamChatContext;
import org.puregxl.site.rag.service.MemoryService;
import org.puregxl.site.rag.service.handler.StreamTaskManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RagChatServiceImplTest {

    private final ConfirmationStore store = mock(ConfirmationStore.class);
    private final McpToolDispatcher tools = mock(McpToolDispatcher.class);

    @AfterEach
    void clearUser() {
        UserContext.removeUserContext();
    }

    @Test
    void streamChatRegistersTaskAndBindsReturnedHandle() {
        ChatPipeLine chatPipeLine = mock(ChatPipeLine.class);
        MemoryService memoryService = mock(MemoryService.class);
        StreamTaskManager streamTaskManager = mock(StreamTaskManager.class);
        StreamCancellationHandle handle = mock(StreamCancellationHandle.class);
        RagChatServiceImpl service = new RagChatServiceImpl(chatPipeLine, memoryService, streamTaskManager, store, tools);

        when(chatPipeLine.execute(any(StreamChatContext.class))).thenReturn(handle);

        service.streamChat("什么是 RAG？", "conv-1", true, new SseEmitter(1000L));

        ArgumentCaptor<StreamChatContext> contextCaptor = ArgumentCaptor.forClass(StreamChatContext.class);
        verify(chatPipeLine).execute(contextCaptor.capture());
        StreamChatContext context = contextCaptor.getValue();
        assertThat(context.getQuestion()).isEqualTo("什么是 RAG？");
        assertThat(context.getConversationId()).isEqualTo("conv-1");
        assertThat(context.isDeepThinking()).isTrue();
        assertThat(context.getTaskId()).isNotBlank();
        assertThat(context.getCallback()).isNotNull();
        verify(streamTaskManager).register(any(), any(), any());
        verify(streamTaskManager).bindHandle(context.getTaskId(), handle);
    }

    @Test
    void stopTaskDelegatesToDistributedTaskManager() {
        ChatPipeLine chatPipeLine = mock(ChatPipeLine.class);
        MemoryService memoryService = mock(MemoryService.class);
        StreamTaskManager streamTaskManager = mock(StreamTaskManager.class);
        RagChatServiceImpl service = new RagChatServiceImpl(chatPipeLine, memoryService, streamTaskManager, store, tools);

        service.stopTask("task-1");

        verify(streamTaskManager).cancel("task-1");
    }

    @Test
    void refusalSettlesOriginalTurnWithoutCallingAnyTool() {
        var pipeline = mock(ChatPipeLine.class);
        var memory = mock(MemoryService.class);
        var tasks = mock(StreamTaskManager.class);
        var service = new RagChatServiceImpl(pipeline, memory, tasks, store, tools);
        UserContext.setUserContext(UserInfoDTO.builder().userId("owner").build());
        var pending = new PendingConfirmation("m1", "c1", "提交申请", false, List.of(), "", "",
                List.of(new ConfirmCall("apply", "提交申请", "{}")));
        when(store.claim("owner", "c1", "m1")).thenReturn(pending);
        when(tasks.markCompleted(any())).thenReturn(true);

        service.confirm("c1", "m1", false, new SseEmitter());

        verifyNoInteractions(tools, pipeline);
        verify(memory).saveConversationTurn(eq("owner"), eq("c1"), eq(ChatMessage.user("提交申请")),
                argThat(reply -> reply.getContent().contains("拒绝")));
    }

    @Test
    void approvesExactSnapshotWithoutReplayingRetrieval() {
        var pipeline = mock(ChatPipeLine.class);
        var tasks = mock(StreamTaskManager.class);
        var service = new RagChatServiceImpl(pipeline, mock(MemoryService.class), tasks, store, tools);
        UserContext.setUserContext(UserInfoDTO.builder().userId("owner").build());
        var call = new ConfirmCall("apply", "提交申请", "{\"id\":17}");
        var pending = new PendingConfirmation("m1", "c1", "提交申请", true, List.of(), "", "", List.of(call));
        when(store.claim("owner", "c1", "m1")).thenReturn(pending);
        when(tools.executeConfirmed(call)).thenReturn("业务回单 42");

        service.confirm("c1", "m1", true, new SseEmitter());

        verify(tools).executeConfirmed(call);
        verify(pipeline).answerAfterConfirmation(any(), eq(pending), contains("业务回单 42"));
        verify(pipeline, never()).execute(any());
    }
}
