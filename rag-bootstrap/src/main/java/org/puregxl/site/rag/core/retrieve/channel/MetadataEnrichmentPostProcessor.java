package org.puregxl.site.rag.core.retrieve.channel;

import lombok.RequiredArgsConstructor;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.knowledge.dao.entity.KnowledgeChunkDO;
import org.puregxl.site.knowledge.dao.entity.KnowledgeDocumentDO;
import org.puregxl.site.knowledge.dao.mapper.KnowledgeChunkMapper;
import org.puregxl.site.knowledge.dao.mapper.KnowledgeDocumentMapper;
import org.puregxl.site.rag.config.SearchChannelProperties;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 最终证据按批次查询来源文档和分片序号，保留精排顺序。 */
@Component
@RequiredArgsConstructor
public class MetadataEnrichmentPostProcessor implements SearchResultPostProcessor {
    private final KnowledgeChunkMapper chunkMapper;
    private final KnowledgeDocumentMapper docMapper;
    private final SearchChannelProperties properties;

    @Override public String getName() { return "metadata"; }
    @Override public int getOrder() { return 120; }
    @Override public boolean isEnabled() { return properties.isEnrichMetadata(); }

    @Override
    public List<RetrievedChunk> process(String query, List<RetrievedChunk> chunks) {
        var local = chunks.stream().filter(c -> !c.getChannels().contains("web-search") || c.getChannels().size() > 1).toList();
        var ids = local.stream().map(RetrievedChunk::getId).filter(StringUtils::hasText).distinct().toList();
        Map<String, KnowledgeChunkDO> rows = ids.isEmpty() ? Map.of() : chunkMapper.selectByIds(ids).stream()
                .collect(Collectors.toMap(KnowledgeChunkDO::getId, row -> row));
        for (var chunk : local) {
            var row = chunk.getId() == null ? null : rows.get(chunk.getId());
            if (row != null) {
                chunk.setDocId(row.getDocId());
                chunk.setChunkIndex(row.getChunkIndex());
            }
        }
        var docIds = local.stream().map(RetrievedChunk::getDocId).filter(StringUtils::hasText).distinct().toList();
        if (!docIds.isEmpty()) {
            var titles = docMapper.selectByIds(docIds).stream().filter(d -> StringUtils.hasText(d.getDocName()))
                    .collect(Collectors.toMap(KnowledgeDocumentDO::getId, KnowledgeDocumentDO::getDocName));
            local.forEach(c -> {
                if (titles.containsKey(c.getDocId())) {
                    c.setDocName(titles.get(c.getDocId()));
                }
            });
        }
        return chunks;
    }
}
