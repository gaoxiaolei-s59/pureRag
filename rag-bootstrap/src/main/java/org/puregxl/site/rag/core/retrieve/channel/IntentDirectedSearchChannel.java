package org.puregxl.site.rag.core.retrieve.channel;

import cn.hutool.core.util.StrUtil;
import lombok.RequiredArgsConstructor;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.rag.config.SearchChannelProperties;
import org.puregxl.site.rag.core.intent.SubQuestionIntent;
import org.puregxl.site.rag.enums.SearchChannelType;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 定向向量检索按集合取证，一份召回可同时归属命中同一集合的多个意图。 */
@Component
@RequiredArgsConstructor
public class IntentDirectedSearchChannel implements SearchChannel {
    private final VectorCollectionRetriever retriever;
    private final RetrievalScopeResolver scopeResolver;
    private final SearchChannelProperties properties;

    @Override public String getName() { return "intent-directed-search"; }
    @Override public Integer priority() { return 10; }
    @Override public SearchChannelType getType() { return SearchChannelType.VECTOR; }

    @Override
    public boolean isEnabled(SubQuestionIntent subIntent) {
        var channels = properties.getChannels();
        if (subIntent == null || StrUtil.isBlank(subIntent.getSubQuestion()) || !channels.getIntentChannel().isEnabled()) {
            return false;
        }
        var scope = scopeResolver.resolve(subIntent);
        return scope.directed() || (!channels.getVectorChannel().isEnabled() && !scope.intents().isEmpty());
    }

    @Override
    public SearchChannelResult search(SubQuestionIntent subIntent, int defaultTopK) {
        List<RetrievedChunk> chunks = List.of();
        Map<String, List<RetrievedChunk>> intentChunks = new LinkedHashMap<>();
        if (isEnabled(subIntent)) {
            var scope = scopeResolver.resolve(subIntent);
            var channels = properties.getChannels();
            int fallback = VectorCollectionRetriever.scaledBudget(defaultTopK, channels.getIntentChannel().getTopKMultiplier());
            int budget = scope.intents().stream().mapToInt(score -> {
                Integer depth = score.getIntentNode().getTopK();
                return depth != null && depth > 0 ? depth : fallback;
            }).max().orElse(fallback);
            int candidateLimit = properties.getFusion().getRerankCandidateLimit();
            if (candidateLimit > 0) budget = Math.min(budget, candidateLimit);
            var quota = ScopeQuota.split(scope, budget, channels.getVectorChannel().isEnabled() ? properties.getSupplementRatio() : 0);
            chunks = retriever.search(subIntent.getSubQuestion(), scope.boundCollections(), scope.supplementCollections(), quota);

            for (var score : scope.intents()) {
                var node = score.getIntentNode();
                var owned = chunks.stream().filter(chunk -> node.getCollectionName().trim().equals(chunk.getCollectionName())).toList();
                if (!owned.isEmpty()) intentChunks.put(node.getId(), owned);
            }
        }
        return SearchChannelResult.builder().searchChannelType(getType()).channelName(getName())
                .retrievedChunks(chunks).intentChunks(intentChunks).build();
    }
}
