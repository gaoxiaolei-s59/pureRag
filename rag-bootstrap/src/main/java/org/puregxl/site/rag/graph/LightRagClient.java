package org.puregxl.site.rag.graph;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource.IndexChunk;
import org.puregxl.site.knowledge.util.KnowledgeChunkHashUtils;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

@Component
@ConditionalOnProperty(name = "rag.graph.type", havingValue = "lightrag")
class LightRagClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final MediaType JSON_TYPE = MediaType.get("application/json");
    private static final int BATCH_SIZE = 50;
    private final OkHttpClient http;
    private final GraphProperties.LightRag config;

    LightRagClient(@Qualifier("syncHttpClient") OkHttpClient http, GraphProperties properties) {
        this.config = properties.getLightrag();
        this.http = http.newBuilder().callTimeout(Duration.ofSeconds(Math.max(1, config.getTimeoutSeconds()))).build();
    }

    /** 图谱只提供引用及其排序。无可追溯来源的生成文本不能参与知识库召回。 */
    List<GraphSource> query(String question, int topK) throws IOException {
        var response = request("POST", "/query", Map.of("query", question, "mode", config.getQueryMode(),
                "only_need_context", true, "include_references", true, "top_k", topK, "chunk_top_k", topK));
        var refs = new LinkedHashSet<GraphSource>();
        for (JsonNode ref : response.path("references")) {
            GraphSource source = GraphSource.parse(ref.path("file_path").asText(""));
            if (source != null) {
                refs.add(source);
            }
        }
        return List.copyOf(refs);
    }

    /**
     * 同步一个文档的可见分块。相同版本不重复写，先提交新增版本，再精确删除本应用的旧版本。
     * 查询端同时校验实时数据库，即使远端异步处理、删除失败或变更部分完成，旧正文也不会返回。
     */
    void replace(String docId, List<IndexChunk> chunks, String collectionFilter) throws IOException {
        String collectionHash = StringUtils.hasText(collectionFilter) ? KnowledgeChunkHashUtils.sha256(collectionFilter) : null;
        var desired = new LinkedHashMap<GraphSource, String>();
        for (IndexChunk chunk : chunks) {
            if (StringUtils.hasText(chunk.content()) && (collectionHash == null || collectionFilter.equals(chunk.collectionName()))) {
                desired.put(GraphSource.from(chunk), chunk.content());
            }
        }
        var present = new HashSet<GraphSource>();
        var obsolete = new ArrayList<String>();
        boolean retryFailed = false;
        int page = 1;
        boolean more;
        do {
            var listing = request("POST", "/documents/paginated", Map.of("page", page++, "page_size", 100,
                    "sort_field", "created_at", "sort_direction", "asc"));
            if (!listing.path("documents").isArray() || !listing.path("pagination").has("has_next")) {
                throw new IOException("LightRAG 文档列表缺少分页信息");
            }
            for (var doc : listing.get("documents")) {
                var source = GraphSource.parse(doc.path("file_path").asText(""));
                if (source == null || !docId.equals(source.docId())
                        || (collectionHash != null && !collectionHash.equals(source.collectionHash()))) {
                    continue;
                }
                if (desired.containsKey(source)) {
                    if ("failed".equalsIgnoreCase(doc.path("status").asText())) {
                        // 先清理失败记录；远端确认删除后由下一次同步重新送入该版本。
                        obsolete.add(doc.path("id").asText());
                        retryFailed = true;
                    }
                    present.add(source);
                } else if (doc.path("id").isTextual()) {
                    obsolete.add(doc.get("id").asText());
                }
            }
            more = listing.path("pagination").path("has_next").asBoolean();
        } while (more);
        var additions = desired.keySet().stream().filter(source -> !present.contains(source)).toList();
        for (int start = 0; start < additions.size(); start += BATCH_SIZE) {
            var batch = additions.subList(start, Math.min(start + BATCH_SIZE, additions.size()));
            // 远端按文本摘要去重；相同正文的两个业务分块仍应保留各自的来源。
            var texts = batch.stream().map(source -> desired.get(source) + "\n\n[来源分块 " + source.chunkId() + "]").toList();
            var result = request("POST", "/documents/texts", Map.of("texts", texts,
                    "file_sources", batch.stream().map(GraphSource::fileName).toList()));
            if (!"success".equals(result.path("status").asText())) {
                throw new IOException("LightRAG 未接受全部分块，状态：" + result.path("status").asText());
            }
        }
        if (!obsolete.isEmpty()) {
            var result = request("DELETE", "/documents/delete_document", Map.of("doc_ids", obsolete));
            if (!List.of("success", "deletion_started").contains(result.path("status").asText())) {
                throw new IOException("LightRAG 未接受删除，状态：" + result.path("status").asText());
            }
        }
        if (retryFailed) {
            throw new IOException("LightRAG 失败版本已申请清理，待重新索引");
        }
    }

    private JsonNode request(String method, String path, Object payload) throws IOException {
        var request = new Request.Builder().url(config.getBaseUrl().replaceFirst("/+$", "") + path)
                .method(method, RequestBody.create(JSON.writeValueAsBytes(payload), JSON_TYPE));
        if (StringUtils.hasText(config.getApiKey())) {
            request.header("X-API-Key", config.getApiKey());
        }
        try (var response = http.newCall(request.build()).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new IOException("LightRAG " + path + " HTTP " + response.code());
            }
            var result = JSON.readTree(response.body().byteStream());
            if (result == null || !result.isObject()) {
                throw new IOException("LightRAG " + path + " 响应格式错误");
            }
            return result;
        }
    }
}
