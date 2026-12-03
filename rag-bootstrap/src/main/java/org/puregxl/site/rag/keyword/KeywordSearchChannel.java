package org.puregxl.site.rag.keyword;

import co.elastic.clients.elasticsearch.core.search.Hit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource.IndexChunk;
import org.puregxl.site.rag.config.SearchChannelProperties;
import org.puregxl.site.rag.core.intent.SubQuestionIntent;
import org.puregxl.site.rag.core.retrieve.channel.RetrievalScopeResolver;
import org.puregxl.site.rag.core.retrieve.channel.ScopeQuota;
import org.puregxl.site.rag.core.retrieve.channel.SearchChannel;
import org.puregxl.site.rag.core.retrieve.channel.SearchChannelResult;
import org.puregxl.site.rag.enums.SearchChannelType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "rag.keyword.type", havingValue = "es")
class KeywordSearchChannel implements SearchChannel {
    private final KeywordIndex index;
    private final KnowledgeIndexSource source;
    private final RetrievalScopeResolver scopeResolver;
    private final SearchChannelProperties properties;

    @Override
    public SearchChannelResult search(SubQuestionIntent subIntent, int defaultTopK) {
        var scope = scopeResolver.resolve(subIntent);
        var quota = ScopeQuota.split(scope, defaultTopK, properties.getSupplementRatio());
        try {
            String question = subIntent.getSubQuestion();
            var hits = new ArrayList<>(index.search(question, scope.targetCollections(), quota.primary()));
            // 未命中库共享独立的补充名额，其故障不应丢弃已取得的主路证据。
            if (quota.supplement() > 0) {
                try {
                    hits.addAll(index.search(question, scope.supplementCollections(), quota.supplement()));
                } catch (IOException | RuntimeException ex) {
                    log.warn("关键词补充路检索失败", ex);
                }
            }
            var visible = new HashSet<>(source.visibleChunks(hits.stream().map(hit -> hit.id()).distinct().toList()));
            var chunks = hits.stream().filter(h -> visible.contains(h.source()))
                    .sorted(Comparator.comparing((Hit<IndexChunk> h) -> h.score(), Comparator.nullsLast(Comparator.reverseOrder())))
                    .map(h -> RetrievedChunk.builder().id(h.id()).docId(h.source().docId())
                            .collectionName(h.source().collectionName())
                            .text(h.source().content()).score(h.score() == null ? 0F : h.score().floatValue()).build())
                    .toList();
            return SearchChannelResult.builder().channelName(getName()).searchChannelType(getType())
                    .retrievedChunks(chunks).intentChunks(Map.of()).build();
        } catch (IOException ex) {
            throw new UncheckedIOException("Elasticsearch 关键词检索失败", ex);
        }
    }

    @Override
    public boolean isEnabled(SubQuestionIntent subIntent) {
        return subIntent != null && subIntent.getSubQuestion() != null && !subIntent.getSubQuestion().isBlank();
    }

    @Override
    public String getName() {
        return "keyword-search";
    }

    @Override
    public Integer priority() {
        return 20;
    }

    @Override
    public SearchChannelType getType() {
        return SearchChannelType.KEYWORD;
    }
}
