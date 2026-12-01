package org.puregxl.site.rag.confirm;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.puregxl.site.framework.exception.ClientException;
import org.puregxl.site.infra.framework.convention.ChatMessage;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "RAG_CONFIRM_TEST_REDIS_URL", matches = ".+")
class ConfirmationStoreRedisTest {
    private static RedissonClient redis;
    private static ConfirmationStore store;
    private final String owner = UUID.randomUUID().toString();
    private final String conversation = UUID.randomUUID().toString();

    @BeforeAll
    static void connect() {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getenv("RAG_CONFIRM_TEST_REDIS_URL"));
        redis = Redisson.create(config);
        store = new ConfirmationStore(redis);
    }

    @AfterAll
    static void disconnect() {
        redis.shutdown();
    }

    @Test
    void restoresExactSnapshotAndOnlyProjectsUserVisibleFields() {
        var pending = pending(conversation, "m1");
        store.save(owner, pending);
        // 模拟刷新后由另一实例接手，卡片和执行参数均来自 Redis。
        var otherInstance = new ConfirmationStore(redis);
        assertThat(otherInstance.find(owner, conversation)).isEqualTo(
                new ConfirmationCard("m1", conversation, pending.question(), pending.calls()));
        assertThat(otherInstance.claim(owner, conversation, "m1")).isEqualTo(pending);
        assertThat(store.find(owner, conversation)).isNull();
    }

    @Test
    void rejectsCollisionAndStaleMessageWithoutConsumingTheCurrentRequest() {
        store.save(owner, pending(conversation, "first"));
        assertThatThrownBy(() -> store.save(owner, pending(conversation, "second")))
                .isInstanceOf(ClientException.class).hasMessageContaining("待确认");
        assertThatThrownBy(() -> store.claim(owner, conversation, "second")).isInstanceOf(ClientException.class);
        assertThat(store.claim(owner, conversation, "first").messageId()).isEqualTo("first");
        store.save(owner, pending(conversation, "second"));
        assertThatThrownBy(() -> store.claim(owner, conversation, "first")).isInstanceOf(ClientException.class);
        assertThat(store.claim(owner, conversation, "second").messageId()).isEqualTo("second");
    }

    @Test
    void rejectsOtherOwnersAndDisambiguatesDelimitersInKeys() {
        var first = pending("nested:" + conversation, "a");
        var second = pending(conversation, "b");
        store.save(owner, first);
        assertThat(store.find(owner + ":nested", conversation)).isNull();
        assertThatThrownBy(() -> store.claim(owner + ":nested", conversation, "a")).isInstanceOf(ClientException.class);
        store.save(owner + ":nested", second);
        assertThat(store.claim(owner, first.conversationId(), "a")).isEqualTo(first);
        assertThat(store.claim(owner + ":nested", conversation, "b")).isEqualTo(second);
    }

    @Test
    void onlyOneConcurrentClaimCanExecute() throws Exception {
        store.save(owner, pending(conversation, "concurrent"));
        var pool = Executors.newFixedThreadPool(8);
        try {
            Callable<Boolean> claim = () -> {
                try {
                    store.claim(owner, conversation, "concurrent");
                    return true;
                } catch (ClientException staleRequest) {
                    return false;
                }
            };
            var attempts = pool.invokeAll(java.util.Collections.nCopies(16, claim));
            var results = new ArrayList<Boolean>();
            for (var attempt : attempts) {
                results.add(attempt.get(5, TimeUnit.SECONDS));
            }
            assertThat(results).filteredOn(Boolean::booleanValue).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void expiresAfterFifteenMinutesAndFailsClosedAfterRedisExpiration() {
        var pending = pending(conversation, "expired");
        store.save(owner, pending);
        var bucket = redis.getBucket(ConfirmationStore.key(owner, conversation));
        assertThat(bucket.remainTimeToLive()).isBetween(Duration.ofMinutes(14).toMillis(), Duration.ofMinutes(15).toMillis());
        bucket.expire(Duration.ZERO);
        assertThat(store.find(owner, conversation)).isNull();
        assertThatThrownBy(() -> store.claim(owner, conversation, "expired")).isInstanceOf(ClientException.class);
        store.save(owner, pending(conversation, "next"));
        assertThat(store.claim(owner, conversation, "next").messageId()).isEqualTo("next");
    }

    private PendingConfirmation pending(String conversationId, String messageId) {
        return new PendingConfirmation(messageId, conversationId, "确认操作？", true,
                List.of(ChatMessage.user("上一轮"), ChatMessage.assistant("上次回答", "思考", 2)),
                "知识库命中", "已读工具结果", List.of(new ConfirmCall("write", "写入", "{\"key\":\"值\"}")));
    }
}
