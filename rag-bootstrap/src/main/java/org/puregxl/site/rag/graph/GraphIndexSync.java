package org.puregxl.site.rag.graph;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.puregxl.site.knowledge.event.KnowledgeDocumentChanged;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource;
import org.redisson.api.RScoredSortedSet;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "rag.graph.type", havingValue = "lightrag")
class GraphIndexSync implements ApplicationRunner {
    private static final String QUEUE = "pureragent:graph-sync:pending";
    private final KnowledgeIndexSource source;
    private final LightRagClient graph;
    private final RedissonClient redis;
    private final GraphProperties properties;

    /** 业务事务提交后放入持久化待处理集合，重复变更合并；远端异步入库不占用业务请求线程。 */
    @TransactionalEventListener(fallbackExecution = true)
    public void changed(KnowledgeDocumentChanged event) {
        enqueue(event.docId(), null);
    }

    /** 可选的启动回填。分页遍历含逻辑删除记录的文档清单，修复漏同步和远端残留。 */
    @Override
    public void run(ApplicationArguments args) {
        if (properties.isRebuildOnStartup()) {
            String cursor = null;
            List<String> page;
            while (!(page = source.nextDocuments(cursor)).isEmpty()) {
                for (String docId : page) {
                    enqueue(docId, properties.getRebuildCollection());
                }
                cursor = page.get(page.size() - 1);
            }
        }
    }

    private RScoredSortedSet<String> pending() {
        return redis.getScoredSortedSet(QUEUE, StringCodec.INSTANCE);
    }

    private void enqueue(String docId, String collectionFilter) {
        // 为每次提交提供独立代次；远端请求期间到达的新变更不能被当前 worker 的成功确认覆盖。
        String key = docId + "\n" + (collectionFilter == null ? "" : collectionFilter);
        String script = """
                local previous = tonumber(redis.call('zscore', KEYS[1], ARGV[1])) or 0
                local score = math.max(previous + 1, tonumber(ARGV[2]))
                return redis.call('zadd', KEYS[1], score, ARGV[1])
                """;
        redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, script, RScript.ReturnType.LONG,
                List.of(QUEUE), key, Long.toString(System.currentTimeMillis()));
    }

    /** 每批只处理已到期的文档。在锁内先重新读数据库，再提交远端变更；失败延后重试。 */
    @Scheduled(fixedDelayString = "${rag.graph.sync-delay-ms:5000}")
    public void synchronizePending() {
        var queue = pending();
        var entries = queue.entryRange(0D, true, (double) System.currentTimeMillis(), true, 0, 20);
        for (var entry : entries) {
            String key = entry.getValue();
            String[] parts = key.split("\n", 2);
            var lock = redis.getLock("pureragent:graph-sync:doc:" + parts[0]);
            if (!lock.tryLock()) {
                continue;
            }
            try {
                graph.replace(parts[0], source.document(parts[0]), parts[1]);
                finish(key, entry.getScore(), true);
            } catch (Exception ex) {
                log.warn("图谱文档同步待重试，docId={}", parts[0], ex);
                finish(key, entry.getScore(), false);
            } finally {
                lock.unlock();
            }
        }
    }

    /** 比较代次后原子确认，任务处理中再次提交的变更保持待处理。 */
    private void finish(String key, double version, boolean success) {
        String script = """
                if tonumber(redis.call('zscore', KEYS[1], ARGV[1])) == tonumber(ARGV[2]) then
                    if ARGV[3] == 'done' then return redis.call('zrem', KEYS[1], ARGV[1]) end
                    return redis.call('zadd', KEYS[1], ARGV[3], ARGV[1])
                end
                return 0
                """;
        redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, script,
                RScript.ReturnType.LONG, List.of(QUEUE),
                key, Long.toString((long) version), success ? "done" : Long.toString(System.currentTimeMillis() + 30_000));
    }
}
