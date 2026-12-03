package org.puregxl.site.rag.core.retrieve.channel;

import org.junit.jupiter.api.Test;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.rag.config.SearchChannelProperties;
import org.puregxl.site.rag.enums.SearchChannelType;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class FusionPostProcessorTest {
    private final SearchChannelProperties settings = new SearchChannelProperties();
    private final RetrievedChunk first = RetrievedChunk.builder().id("1").text("a").score(0.9F).build();
    private final RetrievedChunk common = RetrievedChunk.builder().id("2").text("b").score(0.1F).build();

    @Test
    void keepsMultiChannelEvidenceWithinBudgetAndPreservesAllOwners() {
        settings.getFusion().setRerankCandidateLimit(1);
        var vector = SearchChannelResult.builder().searchChannelType(SearchChannelType.VECTOR)
                .retrievedChunks(List.of(first, first, common)).intentChunks(Map.of("intent", List.of(common))).build();
        var keyword = SearchChannelResult.builder().searchChannelType(SearchChannelType.KEYWORD)
                .retrievedChunks(List.of(common)).intentChunks(Map.of("other", List.of(common))).build();
        var candidates = new FusionPostProcessor(settings).process("q", List.of(first, common), List.of(vector, keyword));
        assertThat(candidates).singleElement().satisfies(hit -> {
            assertThat(hit.getId()).isEqualTo("2");
            assertThat(hit.getChannels()).containsExactly("vector", "keyword");
            assertThat(hit.getIntentIds()).containsExactly("intent", "other");
            assertThat(hit.getRerankScore()).isNull();
        });
        assertThat(common.getScore()).isEqualTo(0.1F);
    }

    @Test
    void evidenceUsesOnlyRealModelScoresAndKeepsWholePassingBatch() {
        var gate = new EvidenceGatePostProcessor(settings);
        assertThat(gate.process("q", List.of(common))).containsExactly(common);
        var low = first.toBuilder().rerankScore(0.1F).build();
        assertThat(gate.process("q", List.of(low, common))).isEmpty();
        var high = common.toBuilder().rerankScore(0.8F).build();
        assertThat(gate.process("q", List.of(low, high))).containsExactly(low, high);
    }
}
