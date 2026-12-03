package org.puregxl.site.rag.core.retrieve.channel;

import org.puregxl.site.rag.core.intent.NodeScore;

import java.util.List;

/** 每个子问题的有效知识库范围。弱命中的 intents 仅供关闭全局向量时回退到定向检索。 */
public record RetrievalScope(boolean directed, double topScore, List<NodeScore> intents,
                             List<String> targetCollections, List<String> supplementCollections) {
    public List<String> boundCollections() {
        return intents.stream().map(score -> score.getIntentNode().getCollectionName().trim()).distinct().toList();
    }
}
