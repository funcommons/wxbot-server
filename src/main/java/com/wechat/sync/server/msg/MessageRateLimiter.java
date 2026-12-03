package com.wechat.sync.server.msg;

import fun.commons.framework4j.ratelimit.config.RateLimitProperties;
import fun.commons.framework4j.ratelimit.service.RateLimitService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * 按消息类型 / 流的限流裁决（MESSAGE_API_DESIGN §7.3）。
 *
 * <p>端点收敛后不能再按 URL 计数，改为「配额跟着类型走」：计数对象是
 * {@code <前缀>:msg:<push:<type> | pull:<stream>>:<维度>}，配额取自 {@link MessageType#quotaPerMinute()}
 * 与 {@link MessageStream#quotaPerMinute()}。底层仍是框架的 {@link RateLimitService}
 * （Lua 滑动窗口，Redis 故障时内建放行），白名单 IP 口径与现有拦截器一致。
 *
 * <p>维度：HTTP 按客户端 IP（框架 1.10.0 的限制，同现状）；WebSocket 按会话主体。
 */
@Slf4j
@Component
public class MessageRateLimiter {

    /** 一次裁决的结果。 */
    public record Verdict(boolean allowed, int limit, int remaining, int retryAfterSeconds, long resetAtMs) {
        static final Verdict PASS = new Verdict(true, 0, 0, 0, 0);
    }

    private static final long WINDOW_MS = 60_000L;

    private final ObjectProvider<RateLimitService> rateLimitService;
    private final ObjectProvider<RateLimitProperties> rateLimitProperties;

    public MessageRateLimiter(ObjectProvider<RateLimitService> rateLimitService,
                              ObjectProvider<RateLimitProperties> rateLimitProperties) {
        this.rateLimitService = rateLimitService;
        this.rateLimitProperties = rateLimitProperties;
    }

    /** IP 是否在限流白名单（缺省含 127.0.0.1 / ::1，本机自测与集成测试不消耗配额）。 */
    public boolean isWhitelisted(String ip) {
        RateLimitProperties properties = rateLimitProperties.getIfAvailable();
        return properties != null && properties.getWhitelistIps() != null && properties.getWhitelistIps().contains(ip);
    }

    /** 为某维度取一次配额。 */
    public Verdict acquire(String dimension, String bucket, int limitPerMinute) {
        RateLimitService service = rateLimitService.getIfAvailable();
        RateLimitProperties properties = rateLimitProperties.getIfAvailable();
        if (service == null || properties == null) {
            return Verdict.PASS;
        }
        String key = properties.getKeyPrefix() + ":msg:" + bucket + ":" + dimension;
        RateLimitService.AcquireResult result = service.tryAcquire(key, limitPerMinute, WINDOW_MS);
        return new Verdict(result.allowed(), result.limit(), result.limit() - result.currentCount(),
                (int) result.retryAfterSeconds(), result.resetAtMs());
    }
}
