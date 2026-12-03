package com.wechat.sync.server.msg;

import fun.commons.framework4j.accesstoken.context.TokenContext;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 消息接口的调用主体（MESSAGE_API_DESIGN §5.7）：由 {@link MessageAuthenticator} 从令牌解析而来。
 *
 * <p>JWT 主体（client / admin / 续期用的 client refresh）保留 {@code tokenType} / {@code claims} /
 * {@code expireAt}：拉取的长轮询回查、WebSocket 帧都在别的线程上执行业务代码，而既有 Service 读的是
 * 线程绑定的 {@link TokenContext}（如任务归属账号），所以动手前要用 {@link #call} 把上下文重新绑上。
 * consumer 主体不是 JWT（poll_token，sha256 入库比对），{@code claims} 为空、{@code tokenType} 为 null。
 *
 * @param kind      主体类别
 * @param subject   主体的稳定标识：client 取 claims.account，admin 取 claims.uid，consumer 取 consumer_id；
 *                  同时是 {@code mid} 幂等的隔离域与限流维度
 * @param tokenType 令牌型别（{@code client} / {@code admin}），非 JWT 主体为 null
 * @param claims    令牌 claims（不可变副本），非 JWT 主体为空
 * @param expireAt  令牌硬上限（epoch 秒）；非 JWT 主体为 0
 */
public record MessagePrincipal(Kind kind, String subject, String tokenType,
                               Map<String, Object> claims, long expireAt) {

    /** 未带令牌的调用方：只能推送 {@code auth.register}。 */
    public static final MessagePrincipal ANONYMOUS =
            new MessagePrincipal(Kind.ANONYMOUS, "", null, Map.of(), 0);

    public MessagePrincipal {
        // JWT claims 里允许出现 null 值（实测 client refresh 令牌就带），Map.copyOf 遇 null 会抛 NPE：
        // null 值的 claim 与「缺失」等价，这里直接丢掉
        if (claims == null || claims.isEmpty()) {
            claims = Map.of();
        } else {
            Map<String, Object> present = new HashMap<>();
            claims.forEach((key, value) -> {
                if (key != null && value != null) {
                    present.put(key, value);
                }
            });
            claims = Map.copyOf(present);
        }
    }

    public enum Kind {
        /** 未带令牌 */
        ANONYMOUS,
        /** client access 令牌（上报 / 任务） */
        CLIENT,
        /** client refresh 令牌（仅 auth.refresh） */
        CLIENT_REFRESH,
        /** admin 令牌（管理 / 查询 / 事件流） */
        ADMIN,
        /** 订阅消费者（poll_token） */
        CONSUMER
    }

    /** client 主体的归属账号（claims.account）；其它主体为 null。 */
    public String account() {
        Object account = claims.get("account");
        return account == null ? null : String.valueOf(account);
    }

    /** 令牌剩余秒数（非 JWT 主体为 0）。 */
    public long expireInSeconds() {
        return Math.max(0, expireAt - Instant.now().getEpochSecond());
    }

    /** 硬上限的 ISO-8601 表示；管理台固定串等无硬上限的主体为 null。 */
    public String expireAtIso() {
        return expireAt <= 0 ? null : Instant.ofEpochSecond(expireAt).toString();
    }

    /** JWT 主体：在当前线程绑好 TokenContext 执行 {@code action}，结束后清理（非 JWT 主体直接执行）。 */
    public <T> T call(Supplier<T> action) {
        if (tokenType == null) {
            return action.get();
        }
        TokenContext.set(tokenType, new HashMap<>(claims), expireInSeconds());
        try {
            return action.get();
        } finally {
            TokenContext.clear();
        }
    }

    /** {@link #call} 的无返回值版本。 */
    public void run(Runnable action) {
        call(() -> {
            action.run();
            return null;
        });
    }

    /** 是否属于给定类别之一。 */
    public boolean is(Kind... kinds) {
        for (Kind k : kinds) {
            if (k == kind) {
                return true;
            }
        }
        return false;
    }

    /** 幂等隔离域 / 限流维度：匿名主体由调用方按来源 IP 另行覆盖。 */
    public String scope() {
        return kind.name().toLowerCase() + ":" + (subject == null ? "" : subject);
    }

    /** 日志用标识：类别 + 主体，不含任何凭据。 */
    public String label() {
        return kind.name().toLowerCase() + (subject == null || subject.isEmpty() ? "" : ":" + subject);
    }
}
