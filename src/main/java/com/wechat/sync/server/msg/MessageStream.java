package com.wechat.sync.server.msg;

/**
 * 拉取的三条流（MESSAGE_API_DESIGN §6.2）：谁能拉、缺省与上限。
 *
 * <p>{@code task} / {@code delivery} 是租约型流——取件即认领，确认靠上报类请求；
 * {@code event} 是游标型流——只读通知，游标即进度，无需确认。
 */
public enum MessageStream {

    /** client 认领任务：`task.dispatch`，认领即 DISPATCHED。 */
    TASK("task", MessagePrincipal.Kind.CLIENT, 1, 10, 0, 30000),
    /** consumer 认领投递（可见性租约）：`delivery.dispatch`。 */
    DELIVERY("delivery", MessagePrincipal.Kind.CONSUMER, 50, 500, 0, 30000),
    /** admin 通知流：`message.created` / `task.changed` / `delivery.changed`。 */
    EVENT("event", MessagePrincipal.Kind.ADMIN, 100, 500, 25000, 30000);

    /** delivery 流的配额（次 / 分钟；沿用原订阅 POLL 域的 600 档——消费者按 SQS 式长轮询拉取） */
    public static final int DELIVERY_QUOTA_PER_MINUTE = 600;

    private final String code;
    private final MessagePrincipal.Kind kind;
    private final int defaultLimit;
    private final int maxLimit;
    private final int defaultWaitMs;
    private final int maxWaitMs;

    MessageStream(String code, MessagePrincipal.Kind kind, int defaultLimit, int maxLimit,
                  int defaultWaitMs, int maxWaitMs) {
        this.code = code;
        this.kind = kind;
        this.defaultLimit = defaultLimit;
        this.maxLimit = maxLimit;
        this.defaultWaitMs = defaultWaitMs;
        this.maxWaitMs = maxWaitMs;
    }

    /** 线上流名。 */
    public String code() {
        return code;
    }

    /** 可拉取该流的主体类别。 */
    public MessagePrincipal.Kind kind() {
        return kind;
    }

    public int defaultLimit() {
        return defaultLimit;
    }

    public int maxLimit() {
        return maxLimit;
    }

    /** HTTP 下的缺省 {@code wait_ms}（WebSocket 上缺省取传输上限）。 */
    public int defaultWaitMs() {
        return defaultWaitMs;
    }

    /** HTTP 下的 {@code wait_ms} 上限。 */
    public int maxWaitMs() {
        return maxWaitMs;
    }

    /** 限流配额（次 / 分钟）。 */
    public int quotaPerMinute() {
        return this == DELIVERY ? DELIVERY_QUOTA_PER_MINUTE : MessageType.DEFAULT_QUOTA_PER_MINUTE;
    }

    public boolean allows(MessagePrincipal principal) {
        return principal != null && principal.is(kind);
    }

    /** 按线上流名查找；非法返回空。 */
    public static java.util.Optional<MessageStream> of(String code) {
        for (MessageStream s : values()) {
            if (s.code.equals(code)) {
                return java.util.Optional.of(s);
            }
        }
        return java.util.Optional.empty();
    }
}
