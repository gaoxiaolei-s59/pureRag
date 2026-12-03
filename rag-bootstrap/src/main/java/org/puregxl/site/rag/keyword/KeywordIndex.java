package org.puregxl.site.rag.keyword;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.search.Hit;
import lombok.RequiredArgsConstructor;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource.IndexChunk;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "rag.keyword.type", havingValue = "es")
class KeywordIndex {
    private final ElasticsearchClient client;
    private final KeywordProperties properties;

    /** 同一文档由同步器串行写入。先 upsert 本版分块，再移除不属于这一版的旧分块，重跑可修复部分写入。 */
    void replace(String docId, List<IndexChunk> chunks) throws IOException {
        String index = properties.getIndex();
        ensureIndex(index);
        String generation = UUID.randomUUID().toString();
        for (int start = 0; start < chunks.size(); start += 200) {
            var batch = new BulkRequest.Builder();
            for (IndexChunk chunk : chunks.subList(start, Math.min(start + 200, chunks.size()))) {
                var source = Map.of("id", chunk.id(), "docId", docId, "collectionName", chunk.collectionName(),
                        "content", chunk.content(), "generation", generation);
                batch.operations(op -> op.index(i -> i.index(index).id(chunk.id()).document(source)));
            }
            var result = client.bulk(batch.build());
            if (result.errors()) {
                throw new IOException("关键词索引批量写入失败，docId=" + docId + ", "
                        + result.items().stream().filter(item -> item.error() != null).findFirst().orElseThrow().error().reason());
            }
        }
        // delete_by_query 使用搜索快照，先让刚写入的新代次可见，避免误删同 ID 的最新版本。
        client.indices().refresh(r -> r.index(index));
        var deleted = client.deleteByQuery(d -> d.index(index).refresh(true).query(q -> q.bool(b -> b
                .filter(f -> f.term(t -> t.field("docId").value(docId)))
                .mustNot(f -> f.term(t -> t.field("generation").value(generation))))));
        if (Boolean.TRUE.equals(deleted.timedOut()) || !deleted.failures().isEmpty()) {
            throw new IOException("关键词索引清理旧分块失败，docId=" + docId);
        }
    }

    List<Hit<IndexChunk>> search(String query, List<String> scope, int topK) throws IOException {
        if (scope.isEmpty() || query == null || query.isBlank() || topK <= 0) {
            return List.of();
        }
        var collections = scope.stream().map(FieldValue::of).toList();
        return client.search(s -> s.index(properties.getIndex()).ignoreUnavailable(true).allowNoIndices(true)
                        .size(Math.min(topK, 10000)).query(q -> q.bool(b -> b
                                .must(m -> m.match(mt -> mt.field("content").query(query)))
                                .filter(f -> f.terms(t -> t.field("collectionName").terms(v -> v.value(collections)))))),
                IndexChunk.class).hits().hits();
    }

    private void ensureIndex(String index) throws IOException {
        if (client.indices().exists(e -> e.index(index)).value()) {
            return;
        }
        try {
            client.indices().create(c -> c.index(index).mappings(m -> m
                    .properties("id", p -> p.keyword(k -> k))
                    .properties("docId", p -> p.keyword(k -> k))
                    .properties("collectionName", p -> p.keyword(k -> k))
                    .properties("generation", p -> p.keyword(k -> k))
                    .properties("content", p -> p.text(t -> t.analyzer(properties.getAnalyzer())
                            .searchAnalyzer(properties.getSearchAnalyzer())))));
        } catch (ElasticsearchException ex) {
            if (!"resource_already_exists_exception".equals(ex.error().type())) {
                throw ex;
            }
        }
    }
}
