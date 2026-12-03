package org.puregxl.site.rag.core.retrieve.channel;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.puregxl.site.infra.embedding.EmbeddingService;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.knowledge.dao.entity.KnowledgeBaseDO;
import org.puregxl.site.knowledge.dao.mapper.KnowledgeBaseMapper;
import org.puregxl.site.rag.config.SearchChannelProperties;
import org.puregxl.site.rag.core.intent.IntentNode;
import org.puregxl.site.rag.core.intent.NodeScore;
import org.puregxl.site.rag.core.intent.NodeScoreFilters;
import org.puregxl.site.rag.core.intent.SubQuestionIntent;
import org.puregxl.site.rag.enums.IntentKind;
import org.puregxl.site.rag.retrieval.RagRetrievalService;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class GlobalVectorSearchChannelTest {
    private final EmbeddingService embeddings = mock(EmbeddingService.class);
    private final RagRetrievalService vectors = mock(RagRetrievalService.class);
    private final KnowledgeBaseMapper bases = mock(KnowledgeBaseMapper.class);
    private final SearchChannelProperties props = new SearchChannelProperties();
    private final NodeScoreFilters filters = new NodeScoreFilters();
    private final RetrievalScopeResolver resolver = new RetrievalScopeResolver(bases, filters, props);
    private final VectorCollectionRetriever retriever = new VectorCollectionRetriever(embeddings, vectors);
    private final GlobalVectorSearchChannel global = new GlobalVectorSearchChannel(retriever, resolver, props);
    private final IntentDirectedSearchChannel directed = new IntentDirectedSearchChannel(retriever, resolver, props);

    @BeforeEach
    void prepare() {
        when(bases.selectList(any())).thenReturn(List.of(base("b", 0), base("a", 0), base(" a ", 0), base("old", 1)));
        when(embeddings.embed("报销")).thenReturn(List.of(0.2F, 0.3F));
    }

    @Test
    void missingScoresAndNullNodesNeverBlockGlobalSearch() {
        assertThat(filters.kb(null)).isEmpty();
        assertThat(filters.mcp(null)).isEmpty();
        assertThat(filters.kb(Arrays.asList(null, new NodeScore()))).isEmpty();
        assertThat(filters.mcp(Arrays.asList(null, new NodeScore()))).isEmpty();
        assertThat(global.isEnabled(new SubQuestionIntent("报销", null))).isTrue();
        assertThat(directed.isEnabled(null)).isFalse();
    }

    @Test
    void lowConfidenceUsesOneGlobalRankingAcrossActiveCollectionsAndEnforcesTotalBudget() {
        var question = question(intent("finance", "a", 0.52), intent("deleted", "old", 0.99));
        when(vectors.searchSimilarChunks(eq("a"), any(), eq(3))).thenReturn(List.of(hit("low", .1F), hit("tie-a", .7F)));
        when(vectors.searchSimilarChunks(eq("b"), any(), eq(3))).thenReturn(List.of(hit("tie-b", .7F), hit("best", .95F)));

        assertThat(directed.isEnabled(question)).isFalse();
        assertThat(global.isEnabled(question)).isTrue();
        var result = global.search(question, 1);
        assertThat(result.getRetrievedChunks()).extracting(RetrievedChunk::getId).containsExactly("best", "tie-a", "tie-b");
        assertThat(result.getRetrievedChunks()).extracting(RetrievedChunk::getCollectionName).containsExactly("b", "a", "b");
        assertThat(result.getIntentChunks()).isEmpty();
        verify(bases).selectList(any());
        verify(vectors, never()).searchSimilarChunks(eq("old"), any(), anyInt());
    }

    @Test
    void strongIntentsSharingACollectionUseOneEmbeddingAndReserveOnlyOneSupplementQuota() {
        var first = intent("finance", "a", .75);
        first.getIntentNode().setTopK(4);
        var second = intent("forms", " a ", .7);
        second.getIntentNode().setTopK(4);
        var question = question(first, first, second);
        when(vectors.searchSimilarChunks(eq("a"), any(), eq(3))).thenReturn(List.of(hit("third", .5F), hit("first", .85F), hit("next", .75F)));
        when(vectors.searchSimilarChunks(eq("b"), any(), eq(1))).thenReturn(List.of(hit("best-overall", .95F), hit("over-quota", .92F)));

        assertThat(global.isEnabled(question)).isFalse();
        assertThat(directed.isEnabled(question)).isTrue();
        var result = directed.search(question, 1);
        assertThat(result.getRetrievedChunks()).extracting(RetrievedChunk::getId)
                .containsExactly("best-overall", "first", "next", "third");
        assertThat(result.getIntentChunks()).containsOnlyKeys("finance", "forms");
        assertThat(result.getIntentChunks().get("forms")).extracting(RetrievedChunk::getId).containsExactly("first", "next", "third");
        verify(vectors).searchSimilarChunks(eq("a"), any(), eq(3));
        verify(vectors).searchSimilarChunks(eq("b"), any(), eq(1));
        verify(embeddings).embed("报销");
        verify(bases).selectList(any());
    }

    @Test
    void weakIntentOnlyUsesBoundCollectionWhenGlobalChannelIsDisabled() {
        props.getChannels().getVectorChannel().setEnabled(false);
        var question = question(intent("finance", "a", .52));
        assertThat(global.isEnabled(question)).isFalse();
        assertThat(directed.isEnabled(question)).isTrue();
        directed.search(question, 2);
        verify(vectors).searchSimilarChunks(eq("a"), any(), eq(4));
        verify(vectors, never()).searchSimilarChunks(eq("b"), any(), anyInt());
    }

    @Test
    void disabledDirectedChannelFallsBackToAllActiveCollectionsForStrongIntent() {
        props.getChannels().getIntentChannel().setEnabled(false);
        var question = question(intent("finance", "a", .9));
        assertThat(global.isEnabled(question)).isTrue();
        assertThat(directed.isEnabled(question)).isFalse();
        global.search(question, 2);
        verify(vectors).searchSimilarChunks(eq("a"), any(), eq(6));
        verify(vectors).searchSimilarChunks(eq("b"), any(), eq(6));
    }

    @Test
    void budgetOneKeepsPrimaryAndSupplementFailureKeepsDirectedEvidence() {
        var match = intent("finance", "a", .8);
        match.getIntentNode().setTopK(1);
        directed.search(question(match), 8);
        verify(vectors).searchSimilarChunks(eq("a"), any(), eq(1));
        verify(vectors, never()).searchSimilarChunks(eq("b"), any(), anyInt());

        match.getIntentNode().setTopK(4);
        when(vectors.searchSimilarChunks(eq("a"), any(), eq(3))).thenReturn(List.of(hit("kept", .7F)));
        when(vectors.searchSimilarChunks(eq("b"), any(), eq(1))).thenThrow(new IllegalStateException("offline"));
        assertThat(directed.search(question(match), 1).getRetrievedChunks()).extracting(RetrievedChunk::getId).containsExactly("kept");
    }

    private SubQuestionIntent question(NodeScore... scores) {
        return new SubQuestionIntent("报销", List.of(scores));
    }

    private NodeScore intent(String id, String collection, double score) {
        return new NodeScore(score, IntentNode.builder().id(id).kind(IntentKind.KB).kbId(id).collectionName(collection).build());
    }

    private RetrievedChunk hit(String id, float score) {
        return RetrievedChunk.builder().id(id).text(id).score(score).build();
    }

    private KnowledgeBaseDO base(String collection, int deleted) {
        return KnowledgeBaseDO.builder().collectionName(collection).delFlag(deleted).build();
    }
}
