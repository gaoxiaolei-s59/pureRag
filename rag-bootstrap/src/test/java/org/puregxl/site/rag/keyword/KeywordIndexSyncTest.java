package org.puregxl.site.rag.keyword;

import org.junit.jupiter.api.Test;
import org.puregxl.site.knowledge.event.KnowledgeDocumentChanged;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource.IndexChunk;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class KeywordIndexSyncTest {
    @Test
    void defaultConfigurationDoesNotRegisterKeywordClientsOrListeners() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(KeywordConfiguration.class, KeywordSearchChannel.class, KeywordIndexSync.class, KeywordIndex.class);
            context.refresh();
            assertThat(context.getBeansOfType(KeywordSearchChannel.class)).isEmpty();
            assertThat(context.getBeansOfType(KeywordIndexSync.class)).isEmpty();
            assertThat(context.getBeansOfType(co.elastic.clients.elasticsearch.ElasticsearchClient.class)).isEmpty();
        }
    }

    @Test
    void rebuildAndOnlineChangesReadFreshStateUnderTheSameDocumentLock() throws Exception {
        var index = mock(KeywordIndex.class);
        var source = mock(KnowledgeIndexSource.class);
        var redis = mock(RedissonClient.class);
        var lock = mock(RLock.class);
        var properties = new KeywordProperties();
        var sync = new KeywordIndexSync(source, index, properties, redis);
        var active = List.of(new IndexChunk("1", "doc", "kb", "new"));
        when(redis.getLock("pureragent:keyword-sync:doc")).thenReturn(lock);
        when(source.nextDocuments(null)).thenReturn(List.of("doc"));
        when(source.nextDocuments("doc")).thenReturn(List.of());
        when(source.document("doc")).thenReturn(active).thenReturn(List.of());

        sync.run(null);
        verifyNoInteractions(source, index, lock);
        properties.setRebuildOnStartup(true);
        sync.run(null);
        sync.onDocumentChanged(new KnowledgeDocumentChanged("doc"));

        var calls = inOrder(lock, source, index);
        calls.verify(lock).lock();
        calls.verify(source).document("doc");
        calls.verify(index).replace("doc", active);
        calls.verify(lock).unlock();
        calls.verify(lock).lock();
        calls.verify(source).document("doc");
        calls.verify(index).replace("doc", List.of());
        calls.verify(lock).unlock();
    }
}
