package org.puregxl.site.rag.core.retrieve.channel;

import lombok.RequiredArgsConstructor;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.rag.config.SearchChannelProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 根据每一路原始名次融合候选，同时保留各路与意图归属供评测。 */
@Component
@RequiredArgsConstructor
public class FusionPostProcessor implements SearchResultPostProcessor {
    private final SearchChannelProperties properties;

    @Override public String getName() { return "fusion"; }
    @Override public int getOrder() { return 5; }
    @Override public boolean isEnabled() { return true; }

    @Override
    public List<RetrievedChunk> process(String query, List<RetrievedChunk> chunks) {
        return process(query, chunks, List.of());
    }

    @Override
    public List<RetrievedChunk> process(String query, List<RetrievedChunk> chunks, List<SearchChannelResult> results) {
        var fusion = properties.getFusion();
        Map<String, Hit> hits = new HashMap<>();
        int activeChannels = 0;
        for (var result : results) {
            if (result.getRetrievedChunks() == null || result.getRetrievedChunks().isEmpty()) {
                continue;
            }
            activeChannels++;
            String channel = result.getSearchChannelType() == null
                    ? result.getChannelName() : result.getSearchChannelType().getCode();
            double weight = fusion.getChannelWeights().getOrDefault(channel, 1.0);
            Set<String> seen = new LinkedHashSet<>();
            for (var chunk : result.getRetrievedChunks()) {
                if (chunk != null && seen.add(chunk.identityKey())) {
                    Hit hit = hits.computeIfAbsent(chunk.identityKey(), ignored -> new Hit());
                    hit.channels.add(channel);
                    hit.score += weight / (Math.max(0, fusion.getRrfK()) + (double) seen.size());
                }
            }
            if (result.getIntentChunks() != null) {
                result.getIntentChunks().forEach((intent, owned) -> owned.forEach(chunk -> {
                    Hit hit = hits.get(chunk.identityKey());
                    if (hit != null) {
                        hit.intents.add(intent);
                    }
                }));
            }
        }
        boolean rank = "rrf".equalsIgnoreCase(fusion.getStrategy()) && activeChannels > 1;
        List<RetrievedChunk> candidates = new ArrayList<>(chunks.size());
        for (var chunk : chunks) {
            Hit hit = hits.get(chunk.identityKey());
            if (hit == null) {
                candidates.add(chunk);
                continue;
            }
            candidates.add(chunk.toBuilder().channels(List.copyOf(hit.channels)).intentIds(List.copyOf(hit.intents))
                    .score(rank ? Float.valueOf((float) hit.score) : chunk.getScore()).build());
        }
        if (rank) {
            candidates.sort(Comparator.comparing(RetrievedChunk::getScore, Comparator.reverseOrder()));
        }
        int limit = fusion.getRerankCandidateLimit();
        return limit > 0 && limit < candidates.size() ? List.copyOf(candidates.subList(0, limit)) : candidates;
    }

    private static class Hit {
        private final Set<String> channels = new LinkedHashSet<>();
        private final Set<String> intents = new LinkedHashSet<>();
        private double score;
    }
}
