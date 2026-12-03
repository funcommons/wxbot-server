package com.wechat.sync.server.msg;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import fun.commons.framework4j.web.ApiError;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * {@code mid} 幂等的回执存储（MESSAGE_API_DESIGN §7.2，取代 {@code Idempotency-Key}）。
 *
 * <p>键 {@code msg:idem:<主体>:<mid>}，值 = 首次回执 + 载荷哈希，保留 48 小时。
 * 同 {@code mid} 同载荷 → 回放首次回执；换载荷 → 10501。抢占用 {@code SET NX}：
 * 占位符表示「同 mid 的请求正在执行」，后来者等它完成后回放，绝不并发执行两次。
 *
 * <p><b>Redis 故障时放行</b>：幂等是增强能力，存储读写抛异常只记日志、按「首次请求」处理
 * （JWT 主体本身依赖 Redis，真正会走到这里的只有 consumer 与 Redis 抖动）。
 */
@Slf4j
@Component
public class MessageIdempotencyStore {

    /** 占位符：mid 已被占用、首次回执尚未写入。 */
    static final String IN_PROGRESS = "0";

    private static final TypeReference<List<ApiError>> ERROR_LIST = new TypeReference<>() {
    };

    private final StringRedisTemplate redis;
    private final MessageCodec codec;
    private final MessageProperties properties;

    public MessageIdempotencyStore(StringRedisTemplate redis, MessageCodec codec, MessageProperties properties) {
        this.redis = redis;
        this.codec = codec;
        this.properties = properties;
    }

    /** 一次读取的结果。 */
    public record Lookup(boolean inProgress, String hash, MessageEnvelope reply) {

        static final Lookup NONE = new Lookup(false, null, null);
        static final Lookup BUSY = new Lookup(true, null, null);

        /** 已有首次回执。 */
        public boolean found() {
            return reply != null;
        }
    }

    /** 幂等键。 */
    public String key(String scope, String mid) {
        return "msg:idem:" + scope + ":" + mid;
    }

    /** 抢占 {@code mid}：true = 调用方负责执行；false = 已被占用（随后用 {@link #get} 取结果）。 */
    public boolean acquire(String key) {
        try {
            return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, IN_PROGRESS, ttl()));
        } catch (RuntimeException e) {
            log.warn("[Msg] 幂等存储不可用，按首次请求处理（不回放）: {}", e.toString());
            return true;
        }
    }

    /** 读取占用情况：无记录 / 执行中 / 已有首次回执。 */
    public Lookup get(String key) {
        try {
            String value = redis.opsForValue().get(key);
            if (value == null) {
                return Lookup.NONE;
            }
            if (IN_PROGRESS.equals(value)) {
                return Lookup.BUSY;
            }
            JsonNode node = codec.parse(value);
            return new Lookup(false, node.get("hash").asText(), restore(node.get("reply")));
        } catch (RuntimeException | java.io.IOException e) {
            log.warn("[Msg] 幂等存储不可用，按首次请求处理（不回放）: {}", e.toString());
            return Lookup.NONE;
        }
    }

    /** 写入首次回执；回执超过 {@code idempotency-max-reply-bytes} 时不存（只去重不回放）。 */
    public void save(String key, String hash, MessageEnvelope reply) {
        try {
            String replyJson = codec.write(reply);
            if (replyJson.length() > properties.getIdempotencyMaxReplyBytes()) {
                release(key);
                return;
            }
            // hash 是十六进制串，无需转义；直接拼接省一次树往返
            redis.opsForValue().set(key, "{\"hash\":\"" + hash + "\",\"reply\":" + replyJson + "}", ttl());
        } catch (RuntimeException e) {
            log.warn("[Msg] 幂等回执写入失败（不影响本次响应）: {}", e.toString());
            release(key);
        }
    }

    /** 执行异常时释放占位，让客户端可以用同一 {@code mid} 重试。 */
    public void release(String key) {
        try {
            redis.delete(key);
        } catch (RuntimeException e) {
            log.warn("[Msg] 幂等占位释放失败: {}", e.toString());
        }
    }

    /** 落盘形态（snake_case 键）→ 信封：只取回执业务字段，mid / ts / trace_id 回放时重新生成。 */
    private MessageEnvelope restore(JsonNode r) {
        List<ApiError> errors = r.has("error") && r.get("error").isArray()
                ? codec.mapper().convertValue(r.get("error"), ERROR_LIST) : null;
        return new MessageEnvelope(
                r.has("v") ? r.get("v").intValue() : MessageEnvelope.VERSION,
                null, null, null, r.get("data"),
                null,
                r.has("code") ? r.get("code").intValue() : null,
                r.hasNonNull("message") ? r.get("message").asText() : null,
                errors,
                null, null);
    }

    private Duration ttl() {
        return Duration.ofSeconds(properties.getIdempotencyTtlSeconds());
    }
}
