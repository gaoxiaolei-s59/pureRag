package org.puregxl.site.rag.graph;

import org.junit.jupiter.api.Test;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource.IndexChunk;
import org.puregxl.site.rag.config.SearchChannelProperties;
import org.puregxl.site.rag.core.intent.SubQuestionIntent;
import org.puregxl.site.rag.core.retrieve.channel.RetrievalScope;
import org.puregxl.site.rag.core.retrieve.channel.RetrievalScopeResolver;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class GraphSearchChannelTest {
    private final LightRagClient client = mock(LightRagClient.class);
    private final KnowledgeIndexSource source = mock(KnowledgeIndexSource.class);
    private final RetrievalScopeResolver scopes = mock(RetrievalScopeResolver.class);
    private final GraphSearchChannel channel = new GraphSearchChannel(client, source, scopes, new SearchChannelProperties());
    private final SubQuestionIntent question = new SubQuestionIntent("问题", List.of());

    @Test
    void filtersObsoleteAndInvisibleReferencesBeforeApplyingPrimaryAndSupplementQuotas() throws Exception {
        var target = new IndexChunk("1", "d", "kb", "正文一");
        var changed = new IndexChunk("2", "d", "kb", "新内容");
        var supplement = new IndexChunk("3", "d2", "other", "正文三");
        var extra = new IndexChunk("4", "d2", "other", "额度外");
        var disabled = new IndexChunk("5", "d3", "kb", "已禁用");
        when(scopes.resolve(question)).thenReturn(new RetrievalScope(true, 0.9, List.of(), List.of("kb"), List.of("other")));
        when(client.query("问题", 6)).thenReturn(List.of(GraphSource.from(disabled),
                GraphSource.from(new IndexChunk("2", "d", "kb", "旧内容")), GraphSource.from(supplement),
                GraphSource.from(extra), GraphSource.from(target)));
        when(source.visibleChunks(any())).thenReturn(List.of(target, changed, supplement, extra));

        var hits = channel.search(question, 2).getRetrievedChunks();

        assertThat(hits).extracting(RetrievedChunk::getId).containsExactly("3", "1");
        assertThat(hits).extracting(RetrievedChunk::getDocId).containsExactly("d2", "d");
        assertThat(hits).extracting(RetrievedChunk::getText).containsExactly("正文三", "正文一");
    }

    @Test
    void skipsEmptyScopeAndDegradesOnNetworkFailure() throws Exception {
        when(scopes.resolve(question)).thenReturn(new RetrievalScope(false, 0, List.of(), List.of(), List.of()));
        assertThat(channel.search(question, 2).getRetrievedChunks()).isEmpty();
        verifyNoInteractions(client);

        when(scopes.resolve(question)).thenReturn(new RetrievalScope(false, 0, List.of(), List.of("kb"), List.of()));
        when(client.query("问题", 2)).thenThrow(new IOException("测试远端不可用"));
        assertThat(channel.search(question, 2).getRetrievedChunks()).isEmpty();
        verifyNoInteractions(source);
    }
}
