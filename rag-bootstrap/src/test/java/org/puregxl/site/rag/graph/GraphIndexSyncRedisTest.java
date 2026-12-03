package org.puregxl.site.rag.graph;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.puregxl.site.knowledge.event.KnowledgeDocumentChanged;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource.IndexChunk;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "RAG_GRAPH_TEST_REDIS_URL", matches = ".+")
class GraphIndexSyncRedisTest {
    private static RedissonClient redis;
    private final String docId = UUID.randomUUID().toString();
    private final KnowledgeIndexSource source = mock(KnowledgeIndexSource.class);
    private final LightRagClient graph = mock(LightRagClient.class);
    private final GraphProperties properties = new GraphProperties();

    @BeforeAll
    static void connect() {
        var config = new Config();
        config.useSingleServer().setAddress(System.getenv("RAG_GRAPH_TEST_REDIS_URL"));
        redis = Redisson.create(config);
    }

    @AfterAll
    static void disconnect() {
        redis.shutdown();
    }

    @Test
    void updatesDuringRemoteCallRemainQueuedAndWorkerRestartResumes() throws Exception {
        var sync = new GraphIndexSync(source, graph, redis, properties);
        var previous = List.of(new IndexChunk("c", docId, "kb", "旧内容"));
        var current = List.of(new IndexChunk("c", docId, "kb", "新内容"));
        when(source.document(docId)).thenReturn(previous).thenReturn(current);
        doAnswer(call -> {
            sync.changed(new KnowledgeDocumentChanged(docId));
            return null;
        }).when(graph).replace(docId, previous, "");
        sync.changed(new KnowledgeDocumentChanged(docId));

        sync.synchronizePending();
        var restarted = new GraphIndexSync(source, graph, redis, properties);
        restarted.synchronizePending();
        restarted.synchronizePending();

        verify(graph).replace(docId, previous, "");
        verify(graph).replace(docId, current, "");
    }

    @Test
    void optionalRebuildPagesThroughDeletedDocumentsAndSendsScopedWork() throws IOException {
        properties.setRebuildOnStartup(true);
        properties.setRebuildCollection("kb");
        when(source.nextDocuments(null)).thenReturn(List.of(docId));
        when(source.nextDocuments(docId)).thenReturn(List.of());
        when(source.document(docId)).thenReturn(List.of());

        var sync = new GraphIndexSync(source, graph, redis, properties);
        sync.run(null);
        sync.synchronizePending();
        sync.synchronizePending();

        verify(graph).replace(docId, List.of(), "kb");
        verify(source).nextDocuments(docId);
    }
}
