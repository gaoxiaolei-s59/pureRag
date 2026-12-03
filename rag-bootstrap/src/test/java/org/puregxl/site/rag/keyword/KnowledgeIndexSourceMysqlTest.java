package org.puregxl.site.rag.keyword;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "RAG_KEYWORD_TEST_JDBC_URL", matches = ".+")
class KnowledgeIndexSourceMysqlTest {
    @Test
    void rebuildReadsDeletedDocumentsButOnlyIndexesVisibleChunks() {
        // 临时表限当前连接，关闭连接后由 MySQL 清理。
        try (var db = new SingleConnectionDataSource(System.getenv("RAG_KEYWORD_TEST_JDBC_URL"),
                System.getenv().getOrDefault("RAG_KEYWORD_TEST_DB_USER", "root"),
                System.getenv().getOrDefault("RAG_KEYWORD_TEST_DB_PASSWORD", ""), true)) {
            var jdbc = new JdbcTemplate(db);
            jdbc.execute("CREATE TEMPORARY TABLE t_knowledge_base (id BIGINT PRIMARY KEY, collection_name VARCHAR(64), del_flag INT)");
            jdbc.execute("CREATE TEMPORARY TABLE t_knowledge_document (id BIGINT PRIMARY KEY, kb_id BIGINT, enabled INT, deleted INT)");
            jdbc.execute("CREATE TEMPORARY TABLE t_knowledge_chunk (id BIGINT PRIMARY KEY, doc_id BIGINT, kb_id BIGINT, content TEXT, enabled INT, deleted INT)");
            jdbc.update("INSERT INTO t_knowledge_base VALUES (1, 'active', 0), (2, 'deleted', 1)");
            jdbc.update("""
                    INSERT INTO t_knowledge_document VALUES
                    (2000000000000000001,1,1,0),(2000000000000000002,1,0,0),
                    (2000000000000000003,1,1,1),(2000000000000000004,2,1,0)
                    """);
            jdbc.update("""
                    INSERT INTO t_knowledge_chunk VALUES
                    (10,2000000000000000001,1,'visible',1,0),(11,2000000000000000001,1,'disabled',0,0),
                    (12,2000000000000000001,1,'deleted',1,1),(13,2000000000000000002,1,'disabled doc',1,0),
                    (14,2000000000000000003,1,'deleted doc',1,0),(15,2000000000000000004,2,'deleted kb',1,0)
                    """);
            var source = new KnowledgeIndexSource(new NamedParameterJdbcTemplate(jdbc));
            assertThat(source.document("2000000000000000001")).extracting(KnowledgeIndexSource.IndexChunk::id)
                    .containsExactly("10");
            assertThat(source.visibleChunks(List.of("10", "11", "12", "13", "14", "15")))
                    .extracting(KnowledgeIndexSource.IndexChunk::content).containsExactly("visible");
            assertThat(source.nextDocuments(null)).hasSize(4);
            assertThat(source.nextDocuments("2000000000000000002"))
                    .containsExactly("2000000000000000003", "2000000000000000004");
            assertThat(source.collections()).containsExactly("active");
        }
    }
}
