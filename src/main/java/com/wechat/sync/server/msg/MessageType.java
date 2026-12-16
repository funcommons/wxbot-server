package com.wechat.sync.server.msg;

import com.wechat.sync.server.msg.MessagePrincipal.Kind;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 请求类消息类型目录（MESSAGE_API_DESIGN §5.2–§5.3，共 53 种）。
 *
 * <p>每种类型的四项属性都集中在这里：可推送的主体、{@code mid} 幂等策略、限流配额、类别。
 * 新增类型只需加一个枚举常量并注册对应的处理器，启动期 {@link MessageHandlerRegistry} 会校验
 * 「每个类型恰好一个处理器」，缺了直接拒绝启动。
 */
public enum MessageType {

    // ---------------------------------------------------------------- 上报与任务汇报（9）
    /** 匿名自助注册：一次性注册码即凭证 */
    AUTH_REGISTER("auth.register", Category.COMMAND, Kind.ANONYMOUS, Idempotency.STORE, 6),
    /** client refresh 令牌换新令牌对 */
    AUTH_REFRESH("auth.refresh", Category.COMMAND, Kind.CLIENT_REFRESH, Idempotency.STORE, 0),
    /** 消息批上报 */
    MESSAGE_REPORT("message.report", Category.REPORT, Kind.CLIENT, Idempotency.STORE, 30),
    /** 关系层上报 */
    RELATION_REPORT("relation.report", Category.REPORT, Kind.CLIENT, Idempotency.STORE, 6),
    /** 心跳：重复执行无差别，不存回执 */
    HEARTBEAT_REPORT("heartbeat.report", Category.REPORT, Kind.CLIENT, Idempotency.NATURAL, 0),
    /** 附件字节上传：内容寻址，天然幂等 */
    BLOB_PUT("blob.put", Category.REPORT, Kind.CLIENT, Idempotency.NATURAL, 60),
    /** 任务执行汇报（合并 complete / fail）：凭 lease_id 幂等 */
    TASK_REPORT("task.report", Category.REPORT, Kind.CLIENT, Idempotency.NATURAL, 0),
    /** 任务续租：重复续租无差别 */
    TASK_RENEW("task.renew", Category.COMMAND, Kind.CLIENT, Idempotency.NATURAL, 0),
    /** 投递确认（合并 ack / nack）：凭 lease_id 幂等 */
    DELIVERY_REPORT("delivery.report", Category.REPORT, Kind.CONSUMER, Idempotency.NATURAL, 0),

    // ---------------------------------------------------------------- 账号与令牌（7）
    ACCOUNT_CREATE("account.create", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    ACCOUNT_DELETE("account.delete", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    TOKEN_ISSUE("token.issue", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    ACCOUNT_LIST("account.list", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    ACCOUNT_GET("account.get", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    REG_CODE_ISSUE("reg_code.issue", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    REG_CODE_REVOKE("reg_code.revoke", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    REG_CODE_LIST("reg_code.list", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),

    // ---------------------------------------------------------------- 任务与计划（9）
    TASK_CREATE("task.create", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    TASK_CANCEL("task.cancel", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    TASK_RESET("task.reset", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    TASK_LIST("task.list", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    TASK_RUN_LIST("task_run.list", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    SCHEDULE_CREATE("schedule.create", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    SCHEDULE_LIST("schedule.list", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    SCHEDULE_GET("schedule.get", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    SCHEDULE_UPDATE("schedule.update", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),

    // ---------------------------------------------------------------- 订阅域（12）
    CONSUMER_CREATE("consumer.create", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    CONSUMER_LIST("consumer.list", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    CONSUMER_DELETE("consumer.delete", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    SUBSCRIPTION_CREATE("subscription.create", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    SUBSCRIPTION_UPDATE("subscription.update", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    SUBSCRIPTION_DELETE("subscription.delete", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    SUBSCRIPTION_GET("subscription.get", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    SUBSCRIPTION_LIST("subscription.list", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    /** 订阅条件命中预览：一份条件现在命中哪些会话（管理台表单边填边看；v1.2.0） */
    SUBSCRIPTION_PREVIEW("subscription.preview", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    DELIVERY_LIST("delivery.list", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    DELIVERY_REQUEUE_DEAD("delivery.requeue_dead", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    DELIVERY_REDELIVER("delivery.redeliver", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    /** 跳过：PENDING 出队不投（类 MQ 的 discard；只动投递行，原消息不动；v1.2.1） */
    DELIVERY_SKIP("delivery.skip", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    /** 清队：整订阅 PENDING 全部跳过（类 MQ 的 purge queue；v1.2.1） */
    DELIVERY_SKIP_PENDING("delivery.skip_pending", Category.COMMAND, Kind.ADMIN, Idempotency.STORE, 0),
    /** 队列积压统计：各状态行数总计 + 按订阅分组（订阅记录页的积压概览；v1.2.1） */
    DELIVERY_STATS("delivery.stats", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),

    // ---------------------------------------------------------------- 查询（12）
    CHAT_LIST("chat.list", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    MESSAGE_LIST("message.list", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    MESSAGE_SEARCH("message.search", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    MESSAGE_GET("message.get", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    CONTACT_LIST("contact.list", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    GROUP_MEMBER_LIST("group_member.list", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    ATTACHMENT_GET("attachment.get", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    STATISTIC_DEDUP("statistic.dedup", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    /** 近 N 天每天的入库量（概览页入库趋势图的数据源） */
    STATISTIC_DAILY("statistic.daily", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    INGEST_BATCH_LIST("ingest_batch.list", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    STATUS_GET("status.get", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0),
    BLOB_GET("blob.get", Category.QUERY, Kind.ADMIN, Idempotency.NATURAL, 0);

    // 下发类（服务端 → 客户端，经拉取接口送达）
    /** task 流：任务认领结果 */
    public static final String TASK_DISPATCH = "task.dispatch";
    /** delivery 流：投递认领结果 */
    public static final String DELIVERY_DISPATCH = "delivery.dispatch";
    /** event 流：有新消息入库 */
    public static final String MESSAGE_CREATED = "message.created";
    /** event 流：任务状态变化 */
    public static final String TASK_CHANGED = "task.changed";
    /** event 流：投递状态变化 */
    public static final String DELIVERY_CHANGED = "delivery.changed";

    // 通道级（不带点的名字是保留字，领域类型恒为「资源.动作」两段）
    /** 取件请求：WebSocket 帧，HTTP 下即 POST /v1/pull 的请求体 */
    public static final String PULL = "pull";
    /** WebSocket 握手后的首帧鉴权 */
    public static final String SESSION_OPEN = "session.open";
    /** 帧无法解析时的回执类型（拿不到请求里的 type 时使用） */
    public static final String INVALID = "invalid";

    /** 缺省限流配额（次 / 分钟，对应框架 default-limit 档） */
    public static final int DEFAULT_QUOTA_PER_MINUTE = 120;

    /** 类型名格式：资源.动作，全小写，多词用下划线 */
    public static final String NAME_PATTERN = "^[a-z][a-z0-9]*(_[a-z0-9]+)*\\.[a-z][a-z0-9]*(_[a-z0-9]+)*$";

    private static final Map<String, MessageType> BY_CODE =
            Collections.unmodifiableMap(Arrays.stream(values())
                    .collect(Collectors.toMap(MessageType::code, Function.identity())));

    /** 消息类别（MESSAGE_API_DESIGN §3.2） */
    public enum Category {
        /** 上报：数据上行 */
        REPORT,
        /** 命令：改变状态 */
        COMMAND,
        /** 查询：只读 */
        QUERY
    }

    /** {@code mid} 幂等策略（§7.2） */
    public enum Idempotency {
        /** 存回执 48 小时：同 mid 同载荷回放首次回执，换载荷 10501 */
        STORE,
        /** 不存回执：数据层天然幂等，重复执行无差别 */
        NATURAL
    }

    private final String code;
    private final Category category;
    private final Set<Kind> allowed;
    private final Idempotency idempotency;
    private final int quotaPerMinute;

    MessageType(String code, Category category, Kind allowed, Idempotency idempotency, int quotaPerMinute) {
        this(code, category, EnumSet.of(allowed), idempotency, quotaPerMinute);
    }

    MessageType(String code, Category category, Set<Kind> allowed, Idempotency idempotency,
                int quotaPerMinute) {
        this.code = code;
        this.category = category;
        this.allowed = Collections.unmodifiableSet(EnumSet.copyOf(allowed));
        this.idempotency = idempotency;
        this.quotaPerMinute = quotaPerMinute;
    }

    /** 线上类型名。 */
    public String code() {
        return code;
    }

    public Category category() {
        return category;
    }

    /** 可推送该类型的主体类别。 */
    public Set<Kind> allowed() {
        return allowed;
    }

    public Idempotency idempotency() {
        return idempotency;
    }

    /** 限流配额（次 / 分钟）；0 表示取 {@link #DEFAULT_QUOTA_PER_MINUTE}。 */
    public int quotaPerMinute() {
        return quotaPerMinute > 0 ? quotaPerMinute : DEFAULT_QUOTA_PER_MINUTE;
    }

    public boolean allows(MessagePrincipal principal) {
        return principal != null && allowed.contains(principal.kind());
    }

    /** 按线上类型名查找；不在目录里返回空。 */
    public static Optional<MessageType> of(String code) {
        return Optional.ofNullable(BY_CODE.get(code));
    }

    /** 目录里的全部类型名。 */
    public static Set<String> codes() {
        return BY_CODE.keySet();
    }
}
