package org.puregxl.site.rag.core.retrieve.channel;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.puregxl.site.infra.embedding.EmbeddingService;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.rag.retrieval.RagRetrievalService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 同一子问题只生成一次查询向量，各集合的相似度分数可直接比较。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class VectorCollectionRetriever {
    private final EmbeddingService embeddingService;
    private final RagRetrievalService retrievalService;
    private static final Comparator<RetrievedChunk> BY_SCORE = Comparator.comparingDouble(
            (RetrievedChunk chunk) -> chunk.getScore() != null && Float.isFinite(chunk.getScore())
                    ? chunk.getScore() : Double.NEGATIVE_INFINITY).reversed();

    public List<RetrievedChunk> search(String question, List<String> primary, List<String> supplement, ScopeQuota quota) {
        if (primary.isEmpty() || quota.primary() <= 0) return List.of();
        List<Float> embedding = embeddingService.embed(question.trim());
        if (embedding == null || embedding.isEmpty()) return List.of();
        var ranked = new ArrayList<>(searchGroup(primary, embedding, quota.primary()));
        ranked.addAll(searchGroup(supplement, embedding, quota.supplement()));
        ranked.sort(BY_SCORE);
        return ranked;
    }

    /** 每个库取本路预算条，再跨库稳定排序并截断；单库故障不影响其他库已经返回的证据。 */
    private List<RetrievedChunk> searchGroup(List<String> collections, List<Float> embedding, int budget) {
        if (budget <= 0) return List.of();
        var candidates = new ArrayList<RetrievedChunk>();
        for (String collection : collections) {
            try {
                var chunks = retrievalService.searchSimilarChunks(collection, embedding, budget);
                if (chunks == null) continue;
                for (var chunk : chunks) {
                    if (chunk != null) candidates.add(chunk.toBuilder().collectionName(collection).build());
                }
            } catch (RuntimeException e) {
                log.warn("向量检索集合失败，跳过该库，collection={}", collection, e);
            }
        }
        candidates.sort(BY_SCORE);
        return candidates.subList(0, Math.min(candidates.size(), budget));
    }

    static int scaledBudget(int topK, int multiplier) {
        return (int) Math.min(Integer.MAX_VALUE, (long) Math.max(topK, 1) * Math.max(multiplier, 1));
    }
}
