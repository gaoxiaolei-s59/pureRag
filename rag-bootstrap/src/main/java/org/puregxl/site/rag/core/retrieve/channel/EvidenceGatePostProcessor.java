package org.puregxl.site.rag.core.retrieve.channel;

import lombok.RequiredArgsConstructor;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.rag.config.SearchChannelProperties;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

/** 按整批最高精排分筛选证据。精排服务降级时保留融合结果。 */
@Component
@RequiredArgsConstructor
public class EvidenceGatePostProcessor implements SearchResultPostProcessor {
    private final SearchChannelProperties properties;

    @Override public String getName() { return "evidence-gate"; }
    @Override public int getOrder() { return 110; }
    @Override public boolean isEnabled() { return properties.getEvidence().getMinRerankScore() > 0; }

    @Override
    public List<RetrievedChunk> process(String query, List<RetrievedChunk> chunks) {
        var best = chunks.stream().map(RetrievedChunk::getRerankScore).filter(Objects::nonNull)
                .filter(Float::isFinite).mapToDouble(Float::doubleValue).max();
        return best.isPresent() && best.getAsDouble() < properties.getEvidence().getMinRerankScore()
                ? List.of() : chunks;
    }
}
