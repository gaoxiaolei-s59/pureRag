package org.puregxl.site.rag.keyword;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource.IndexChunk;
import org.puregxl.site.rag.config.SearchChannelProperties;
import org.puregxl.site.rag.core.intent.SubQuestionIntent;
import org.puregxl.site.rag.core.retrieve.channel.RetrievalScope;
import org.puregxl.site.rag.core.retrieve.channel.RetrievalScopeResolver;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "RAG_KEYWORD_TEST_ES_URL", matches = ".+")
class KeywordIndexTest {
    @Test
    void replacesACommittedDocumentAndRestrictsBm25HitsToPermittedCollections() throws Exception {
        var properties = new KeywordProperties();
        properties.setUri(System.getenv("RAG_KEYWORD_TEST_ES_URL"));
        properties.setIndex("ragtest-keyword-it-" + UUID.randomUUID());
        try (var transport = new KeywordConfiguration().keywordTransport(properties)) {
            var client = new co.elastic.clients.elasticsearch.ElasticsearchClient(transport);
            var index = new KeywordIndex(client, properties);
            try {
                index.replace("d1", List.of(new IndexChunk("k1", "d1", "collection-a", "invoice RAG123"),
                        new IndexChunk("k2", "d1", "collection-a", "old invoice")));
                index.replace("d2", List.of(new IndexChunk("k3", "d2", "collection-b", "other invoice")));
                assertThat(index.search("invoice", List.of("collection-a"), 10))
                        .extracting(hit -> hit.source().id()).containsExactlyInAnyOrder("k1", "k2");
                assertThat(index.search("invoice", List.of(), 10)).isEmpty();
                var query = new SubQuestionIntent("invoice", List.of());
                var resolver = mock(RetrievalScopeResolver.class);
                var scope = new RetrievalScope(true, 1, List.of(), List.of("collection-a"), List.of("collection-b"));
                when(resolver.resolve(query)).thenReturn(scope);
                var source = mock(KnowledgeIndexSource.class);
                when(source.visibleChunks(anyCollection())).thenReturn(
                        List.of(new IndexChunk("k1", "d1", "collection-a", "invoice RAG123"),
                                new IndexChunk("k2", "d1", "collection-a", "edited in SQL"),
                                new IndexChunk("k3", "d2", "collection-b", "other invoice")));
                var channel = new KeywordSearchChannel(index, source, resolver, new SearchChannelProperties());
                var verified = channel.search(query, 10).getRetrievedChunks();
                assertThat(verified).extracting(chunk -> chunk.getId()).containsExactlyInAnyOrder("k1", "k3");
                assertThat(verified).extracting(chunk -> chunk.getCollectionName())
                        .containsExactlyInAnyOrder("collection-a", "collection-b");
                index.replace("d1", List.of(new IndexChunk("k1", "d1", "collection-a", "replacement")));
                assertThat(index.search("invoice", List.of("collection-a"), 10)).isEmpty();
                assertThat(index.search("replacement", List.of("collection-a"), 1))
                        .singleElement().satisfies(hit -> assertThat(hit.source().docId()).isEqualTo("d1"));
                index.replace("d2", List.of());
                assertThat(index.search("invoice", List.of("collection-b"), 10)).isEmpty();
            } finally {
                client.indices().delete(d -> d.index(properties.getIndex()).ignoreUnavailable(true));
            }
        }
    }
}
