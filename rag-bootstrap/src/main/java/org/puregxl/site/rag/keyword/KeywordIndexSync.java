package org.puregxl.site.rag.keyword;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.puregxl.site.knowledge.event.KnowledgeDocumentChanged;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource;
import org.redisson.api.RedissonClient;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.io.IOException;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "rag.keyword.type", havingValue = "es")
class KeywordIndexSync implements ApplicationRunner {
    private final KnowledgeIndexSource source;
    private final KeywordIndex index;
    private final KeywordProperties properties;
    private final RedissonClient redis;

    /** 事务回滚不触发同步。ES 可用性不影响已经提交的知识管理操作，失败可从数据库重建。 */
    @TransactionalEventListener(fallbackExecution = true)
    public void onDocumentChanged(KnowledgeDocumentChanged event) {
        try {
            synchronize(event.docId());
        } catch (Exception ex) {
            log.error("关键词索引同步失败，修复后可启用 rag.keyword.rebuild-on-startup 重建，docId={}", event.docId(), ex);
        }
    }

    /** 可选的历史回填。复用在线同步的文档锁和数据库快照，重跑不会创建重复分块。 */
    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (!properties.isRebuildOnStartup()) {
            return;
        }
        String cursor = null;
        int count = 0;
        List<String> page;
        while (!(page = source.nextDocuments(cursor)).isEmpty()) {
            for (String docId : page) {
                synchronize(docId);
                count++;
            }
            cursor = page.get(page.size() - 1);
        }
        log.info("关键词索引重建完成，文档数={}", count);
    }

    private void synchronize(String docId) throws IOException {
        var lock = redis.getLock("pureragent:keyword-sync:" + docId);
        lock.lock();
        try {
            index.replace(docId, source.document(docId));
        } finally {
            lock.unlock();
        }
    }
}
