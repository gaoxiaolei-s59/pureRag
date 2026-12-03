package org.puregxl.site.rag.core.retrieve.channel;

import cn.hutool.core.util.StrUtil;
import lombok.RequiredArgsConstructor;
import org.puregxl.site.knowledge.dao.entity.KnowledgeBaseDO;
import org.puregxl.site.knowledge.dao.mapper.KnowledgeBaseMapper;
import org.puregxl.site.rag.config.SearchChannelProperties;
import org.puregxl.site.rag.core.intent.NodeScore;
import org.puregxl.site.rag.core.intent.NodeScoreFilters;
import org.puregxl.site.rag.core.intent.SubQuestionIntent;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TreeSet;

@Component
@RequiredArgsConstructor
public class RetrievalScopeResolver {
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final NodeScoreFilters filters;
    private final SearchChannelProperties properties;

    /** 通道启用判断与实际检索都读取同一份快照；删库后遗留的意图绑定不能抬高置信度。 */
    public RetrievalScope resolve(SubQuestionIntent question) {
        if (question == null) return new RetrievalScope(false, 0, List.of(), List.of(), List.of());
        return question.resolveScope(() -> loadScope(question));
    }

    private RetrievalScope loadScope(SubQuestionIntent question) {
        var active = new TreeSet<String>();
        for (KnowledgeBaseDO kb : knowledgeBaseMapper.selectList(null)) {
            if (kb != null && (kb.getDelFlag() == null || kb.getDelFlag() == 0) && StrUtil.isNotBlank(kb.getCollectionName())) {
                active.add(kb.getCollectionName().trim());
            }
        }

        var channels = properties.getChannels();
        var matched = new LinkedHashMap<String, NodeScore>();
        for (NodeScore score : filters.kb(question.getNodeScores())) {
            var node = score.getIntentNode();
            if (!Double.isFinite(score.getScore()) || score.getScore() < channels.getIntentChannel().getMinIntentScore()
                    || StrUtil.hasBlank(node.getId(), node.getCollectionName()) || !active.contains(node.getCollectionName().trim())) {
                continue;
            }
            matched.merge(node.getId(), score, (left, right) -> left.getScore() >= right.getScore() ? left : right);
        }
        List<NodeScore> intents = List.copyOf(matched.values());
        double highest = intents.stream().mapToDouble(NodeScore::getScore).max().orElse(0D);
        if (intents.isEmpty() || highest < channels.getVectorChannel().getConfidenceThreshold()) {
            return new RetrievalScope(false, highest, intents, List.copyOf(active), List.of());
        }

        var targets = new LinkedHashSet<String>();
        intents.forEach(score -> targets.add(score.getIntentNode().getCollectionName().trim()));
        return new RetrievalScope(true, highest, intents, List.copyOf(targets),
                active.stream().filter(name -> !targets.contains(name)).toList());
    }
}
