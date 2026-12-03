package org.puregxl.site.rag.graph;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource;
import org.puregxl.site.rag.config.SearchChannelProperties;
import org.puregxl.site.rag.core.intent.SubQuestionIntent;
import org.puregxl.site.rag.core.retrieve.channel.RetrievalScopeResolver;
import org.puregxl.site.rag.core.retrieve.channel.ScopeQuota;
import org.puregxl.site.rag.core.retrieve.channel.SearchChannel;
import org.puregxl.site.rag.core.retrieve.channel.SearchChannelResult;
import org.puregxl.site.rag.enums.SearchChannelType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "rag.graph.type", havingValue = "lightrag")
class GraphSearchChannel implements SearchChannel {
    private final LightRagClient graph;
    private final KnowledgeIndexSource source;
    private final RetrievalScopeResolver scopes;
    private final SearchChannelProperties search;

    @Override
    public String getName() {
        return "graph";
    }

    @Override
    public Integer priority() {
        return 30;
    }

    @Override
    public SearchChannelType getType() {
        return SearchChannelType.GRAPH;
    }

    @Override
    public boolean isEnabled(SubQuestionIntent question) {
        return question != null && StringUtils.hasText(question.getSubQuestion())
                && !scopes.resolve(question).targetCollections().isEmpty();
    }

    /** 全图候选按本地有效知识库和主/补路名额过滤；仅输出已经回源且版本一致的正文。 */
    @Override
    public SearchChannelResult search(SubQuestionIntent question, int topK) {
        List<RetrievedChunk> result = new ArrayList<>();
        try {
            if (topK > 0 && isEnabled(question)) {
                var scope = scopes.resolve(question);
                var quota = ScopeQuota.split(scope, topK, search.getSupplementRatio());
                int budget = (int) Math.min(100, (long) topK * (scope.directed() ? 3 : 1));
                var references = graph.query(question.getSubQuestion(), budget);
                var ids = references.stream().map(GraphSource::chunkId).distinct().toList();
                var visible = source.visibleChunks(ids).stream().collect(Collectors.toMap(
                        KnowledgeIndexSource.IndexChunk::id, Function.identity()));
                int primary = 0;
                int supplement = 0;
                for (int rank = 0; rank < references.size(); rank++) {
                    var ref = references.get(rank);
                    var chunk = visible.get(ref.chunkId());
                    if (chunk == null || !ref.equals(GraphSource.from(chunk))) {
                        continue;
                    }
                    if (primary < quota.primary() && scope.targetCollections().contains(chunk.collectionName())) {
                        primary++;
                    } else if (supplement < quota.supplement() && scope.supplementCollections().contains(chunk.collectionName())) {
                        supplement++;
                    } else {
                        continue;
                    }
                    result.add(RetrievedChunk.builder().id(chunk.id()).docId(chunk.docId()).collectionName(chunk.collectionName())
                            .text(chunk.content()).score(1F / (rank + 1)).build());
                }
            }
        } catch (Exception ex) {
            log.warn("图谱检索失败，本轮跳过图谱证据", ex);
        }
        return SearchChannelResult.builder().channelName(getName()).searchChannelType(getType()).retrievedChunks(result).build();
    }
}
