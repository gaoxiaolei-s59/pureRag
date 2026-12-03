package org.puregxl.site.rag.core.retrieve.channel;

import cn.hutool.core.util.StrUtil;
import lombok.RequiredArgsConstructor;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.rag.config.SearchChannelProperties;
import org.puregxl.site.rag.core.intent.SubQuestionIntent;
import org.puregxl.site.rag.enums.SearchChannelType;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 无有效强命中或关闭定向时，跨全部有效库检索一次。 */
@Component
@RequiredArgsConstructor
public class GlobalVectorSearchChannel implements SearchChannel {
    private final VectorCollectionRetriever retriever;
    private final RetrievalScopeResolver scopeResolver;
    private final SearchChannelProperties properties;

    @Override public String getName() { return "global-vector-search"; }
    @Override public Integer priority() { return 100; }
    @Override public SearchChannelType getType() { return SearchChannelType.GLOBAL; }

    @Override
    public boolean isEnabled(SubQuestionIntent subIntent) {
        var channels = properties.getChannels();
        return subIntent != null && StrUtil.isNotBlank(subIntent.getSubQuestion()) && channels.getVectorChannel().isEnabled()
                && (!channels.getIntentChannel().isEnabled() || !scopeResolver.resolve(subIntent).directed());
    }

    @Override
    public SearchChannelResult search(SubQuestionIntent subIntent, int defaultTopK) {
        List<RetrievedChunk> chunks = List.of();
        if (isEnabled(subIntent)) {
            var scope = scopeResolver.resolve(subIntent);
            // 独立关闭定向通道时，即使意图为强命中，全局通道也要覆盖全部有效集合。
            var collections = new ArrayList<>(scope.targetCollections());
            collections.addAll(scope.supplementCollections());
            int budget = VectorCollectionRetriever.scaledBudget(defaultTopK, properties.getChannels().getVectorChannel().getTopKMultiplier());
            chunks = retriever.search(subIntent.getSubQuestion(), collections, List.of(), new ScopeQuota(budget, 0));
        }
        return SearchChannelResult.builder().searchChannelType(getType()).channelName(getName())
                .retrievedChunks(chunks).intentChunks(Map.of()).build();
    }
}
