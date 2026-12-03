# Elasticsearch BM25 关键词检索

关键词通道适合工单编号、产品型号和专有名词等精确词查询。开启后，每个知识分块在一个共享索引中保存正文、知识库集合名和文档 ID。ES 文档主键与 Milvus 的 chunk ID 一致，便于多通道融合去重。

## 启用

确认应用可以连接 Elasticsearch 8.x、现有 MySQL 和 Redis。在部署的 Spring 配置中加入以下配置，并使用当前环境的连接地址。

```yaml
rag:
  keyword:
    type: es
    uri: http://127.0.0.1:9200
    index: ragtest-keyword-v1
    analyzer: standard
    search-analyzer: standard
    rebuild-on-startup: false
```

未配置 `rag.keyword.type` 时，应用不开启该通道或 ES 同步。若 ES 使用基本认证，可从部署环境注入 `RAG_KEYWORD_USERNAME`、`RAG_KEYWORD_PASSWORD`。HTTPS 使用 JVM 信任库校验证书。应用账号需要该索引的建索引、读写、刷新及按查询删除权限。默认分词器随 ES 提供。若部署已安装 IK，可在创建新索引前分别指定 `ik_max_word` 和 `ik_smart`。

## 存量回填与恢复

1. 首次启用时，在一个应用实例上设置 `rag.keyword.rebuild-on-startup=true` 并启动。选择专用于本应用和当前数据库的索引名。首次同步会自动创建索引和字段映射。
2. 等待该实例日志出现“关键词索引重建完成，文档数=…”。程序按文档 ID 分页读取现有数据库记录，包括已逻辑删除的文档。每个文档都使用与在线更新相同的锁。重复执行可以修复中途失败的写入。
3. 在部署配置中恢复 `rebuild-on-startup=false`。以后新增、编辑、重新分块、启停或删除文档与分块时，应用在数据库写入成功后重新同步对应文档。设置为 `true` 会让该实例每次启动时执行整库扫描。
4. 用已知资料的唯一编号提问，在检索日志中检查 `keyword-search` 的命中。可在 ES 中按 `docId` 或 `collectionName` 的 `term` 查询核对命中 ID。期间发生 ES 或 Redis 故障时，检查“关键词索引同步失败”日志，恢复服务后重新执行回填。

启用时复用现有表 `t_knowledge_base`、`t_knowledge_document` 和 `t_knowledge_chunk`，无需 MySQL 结构变更。关键词命中会与当前启用分块核对。同步延迟可能暂时少召回刚编辑的内容。切换分词器时应选用新索引名进行回填。停用时移除 `rag.keyword.type=es` 的部署配置并重启。

## 运行验证

使用 Java 17 和 Maven，从仓库根目录运行以下命令。ES 测试创建独立的随机索引，结束时删除该索引。MySQL 测试仅在测试连接上创建临时表。

```bash
RAG_KEYWORD_TEST_ES_URL=http://127.0.0.1:9200 \
RAG_KEYWORD_TEST_JDBC_URL='jdbc:mysql://127.0.0.1:3306/rag_keyword_test' \
RAG_KEYWORD_TEST_DB_USER=root \
mvn -pl rag-bootstrap -am \
  -Dtest=KeywordIndexTest,KeywordIndexSyncTest,KnowledgeIndexSourceMysqlTest,KnowledgeChunkServiceImplTest,KnowledgeDocumentServiceImplTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

需要 MySQL 密码时设置 `RAG_KEYWORD_TEST_DB_PASSWORD`。ES 测试使用无认证的隔离实例。两个外部服务测试分别通过对应 URL 环境变量启用。
