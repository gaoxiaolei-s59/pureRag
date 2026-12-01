package org.puregxl.site.rag.confirm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.puregxl.site.framework.exception.ClientException;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;

@Service
@RequiredArgsConstructor
public class ConfirmationStore {
    private static final Duration TTL = Duration.ofMinutes(15);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String STALE_MESSAGE = "该确认请求已失效或已处理";

    private final RedissonClient redis;

    /** 以 SET NX 同时保存快照并设置有效期，保留同一用户会话中最先进入等待状态的卡片。 */
    public void save(String userId, PendingConfirmation pending) {
        if (pending == null || !StringUtils.hasText(pending.messageId()) || pending.calls() == null || pending.calls().isEmpty()) {
            throw new ClientException("待确认的消息和工具调用不能为空");
        }
        RBucket<String> bucket = redis.getBucket(key(userId, pending.conversationId()), StringCodec.INSTANCE);
        try {
            if (!bucket.setIfAbsent(JSON.writeValueAsString(pending), TTL)) {
                throw new ClientException("当前会话已有待确认的工具调用，请先处理该请求");
            }
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("无法保存待确认的工具调用", ex);
        }
    }

    /** 用当前登录用户的身份恢复卡片。读取不会延长确认期限。 */
    public ConfirmationCard find(String userId, String conversationId) {
        RBucket<String> bucket = redis.getBucket(key(userId, conversationId), StringCodec.INSTANCE);
        String snapshot = bucket.get();
        return snapshot == null ? null : ConfirmationCard.from(decode(snapshot));
    }

    /**
     * 同意和拒绝共用领取动作。按原始 JSON 执行 Redis 原子比较删除，
     * 即使读取后卡片过期或被其他请求处理，也只有删除成功的调用方可以使用快照。
     */
    public PendingConfirmation claim(String userId, String conversationId, String messageId) {
        if (!StringUtils.hasText(messageId)) {
            throw new ClientException(STALE_MESSAGE);
        }
        RBucket<String> bucket = redis.getBucket(key(userId, conversationId), StringCodec.INSTANCE);
        String snapshot = bucket.get();
        if (snapshot == null) {
            throw new ClientException(STALE_MESSAGE);
        }
        PendingConfirmation pending = decode(snapshot);
        if (!messageId.equals(pending.messageId()) || !bucket.compareAndSet(snapshot, null)) {
            throw new ClientException(STALE_MESSAGE);
        }
        return pending;
    }

    static String key(String userId, String conversationId) {
        if (!StringUtils.hasText(userId) || !StringUtils.hasText(conversationId)) {
            throw new ClientException("确认工具调用需要登录用户和会话 ID");
        }
        // 用户 ID 的长度明确了分界，ID 自身含有冒号时也不会与其他用户的会话共用 key。
        return "pureragent:confirm:" + userId.length() + ":" + userId + ":" + conversationId;
    }

    private static PendingConfirmation decode(String snapshot) {
        try {
            return JSON.readValue(snapshot, PendingConfirmation.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("无法读取待确认的工具调用", ex);
        }
    }
}
