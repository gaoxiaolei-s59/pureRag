package org.puregxl.site.knowledge.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Map;

@Repository
@RequiredArgsConstructor
public class KnowledgeIndexSource {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record IndexChunk(String id, String docId, String collectionName, String content) {
    }

    private static final String ACTIVE_CHUNKS = """
            SELECT c.id, c.doc_id, k.collection_name, c.content FROM t_knowledge_chunk c
            JOIN t_knowledge_document d ON d.id = c.doc_id AND d.kb_id = c.kb_id
            JOIN t_knowledge_base k ON k.id = d.kb_id
            WHERE c.deleted = 0 AND c.enabled = 1 AND d.deleted = 0 AND d.enabled = 1 AND k.del_flag = 0
            """;
    private static final RowMapper<IndexChunk> CHUNK = (rs, i) -> new IndexChunk(
            rs.getString("id"), rs.getString("doc_id"), rs.getString("collection_name"), rs.getString("content"));
    private final NamedParameterJdbcTemplate jdbc;

    /** 提交后回调可能仍绑定旧事务。单独读取已提交版本，供在线同步和重建共用。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public List<IndexChunk> document(String docId) {
        return jdbc.query(ACTIVE_CHUNKS + " AND c.doc_id = :id", Map.of("id", docId), CHUNK);
    }

    /** ES 故障或同步暂时落后时，只放行数据库中仍然启用且内容一致的命中。 */
    public List<IndexChunk> visibleChunks(Collection<String> ids) {
        return ids.isEmpty() ? List.of() :
                jdbc.query(ACTIVE_CHUNKS + " AND c.id IN (:ids)", Map.of("ids", ids), CHUNK);
    }

    public List<String> collections() {
        return jdbc.queryForList("SELECT DISTINCT collection_name FROM t_knowledge_base WHERE del_flag = 0",
                Map.of(), String.class);
    }

    /** 包含逻辑删除的文档，使历史清理失败的 ES 数据在修复时也能收敛。 */
    public List<String> nextDocuments(String cursor) {
        String condition = cursor == null ? "" : " WHERE id > :cursor";
        return jdbc.queryForList("SELECT id FROM t_knowledge_document" + condition + " ORDER BY id LIMIT 100",
                cursor == null ? Map.of() : Map.of("cursor", cursor), String.class);
    }
}
