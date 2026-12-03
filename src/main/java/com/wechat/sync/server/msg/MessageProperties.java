package com.wechat.sync.server.msg;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 消息化接口配置（{@code wx-sync.msg.*}，MESSAGE_API_DESIGN §6 / §7.4）。
 *
 * <p>每个配置项在 application.yml 里都有注释说明；这里的缺省值与 yml 保持一致，
 * 保证换一份不带该段的配置也能启动。
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "wx-sync.msg")
public class MessageProperties {

    /** 单次推送条数上限（mc-api-spec：N ≤ 100 同步处理）。 */
    private int maxPushMessages = 100;

    /** mid 幂等回执保留秒数（同 Idempotency-Key 的 48h）。 */
    private long idempotencyTtlSeconds = 172800;

    /** 单条幂等回执的最大落盘字节数：超过的回执只去重不回放（查询大结果不占 Redis）。 */
    private long idempotencyMaxReplyBytes = 262144;

    /** HTTP 拉取 {@code wait_ms} 上限。 */
    private int maxWaitMs = 30000;

    /** WebSocket 拉取 {@code wait_ms} 上限。 */
    private int wsMaxWaitMs = 300000;

    /**
     * 同时挂起（长轮询等待中）的拉取上限。到了上限的拉取不进等待队列，按限流同口径回绝
     * （HTTP 429 + 信封 10500 + {@code Retry-After}），调用方稍后重试即可；≤ 0 表示不限制。
     */
    private int maxPendingPulls = 256;

    /** 推送请求体上限（字节；gzip 请求按解压后计）。 */
    private long maxPushBodyBytes = 67108864L;

    /** blob 内联 base64 缺省上限（字节）。 */
    private int maxInlineBlobBytes = 1048576;

    /** {@code inline_max_bytes} 可调上限（防把大文件读进堆）。 */
    private int maxInlineBlobHardBytes = 33554432;

    /** WebSocket 绑定参数。 */
    private Ws ws = new Ws();

    /** 事件流参数。 */
    private Event event = new Event();

    /** {@code wx-sync.msg.ws.*}。 */
    @Getter
    @Setter
    public static class Ws {
        /** 是否开放 `GET /v1/ws`。 */
        private boolean enabled = true;
        /** 连接后必须在此时长内收到 `session.open`，否则以 4408 关闭。 */
        private long authTimeoutMs = 10000;
        /** 会话凭据复验 + 续闲置窗口的节拍（renew-increment 1800s 的 1/3）。 */
        private long renewIntervalMs = 600000;
        /**
         * 同一主体并发连接上限（超出以 4409 关闭）。管理台用的是同一个固定令牌，所有管理员的全部标签页是同一个主体，
         * 所以缺省值按「几个人各开几个标签页」给，而不是按「一台设备一条连接」给。
         */
        private int maxSessionsPerSubject = 16;
        /** 单个文本帧上限（超出以 1009 Message Too Big 关闭；容器缓冲上限与它配成同一个值）。 */
        private int maxFrameBytes = 8388608;
        /** 额外放行的 Origin（逗号分隔；缺省只允许与管理台同源）。 */
        private String allowedOrigins = "";
        /** 服务端 Ping 节拍；连续两次没有 Pong 以 1001 关闭。 */
        private long heartbeatIntervalMs = 25000;
        /** 单会话每分钟帧数上限（超出以 4429 关闭）。 */
        private int maxFramesPerMinute = 600;
        /** {@code session.open} 失败次数上限（每分钟每 IP；超出以 4429 关闭）。 */
        private int sessionOpenFailuresPerMinute = 10;
        /** WebSocket 二进制通道可下发的 blob 上限（字节）；更大的走 {@code GET /v1/blobs/{sha256}}。 */
        private long maxBinaryBlobBytes = 67108864L;
    }

    /** {@code wx-sync.msg.event.*}。 */
    @Getter
    @Setter
    public static class Event {
        /** 只有 create_time 落在此时长内的入库消息才产生 `message.created`（历史回填不产生）。 */
        private long freshWindowSeconds = 600;
        /** 事件表保留天数（每日清理）。 */
        private int retentionDays = 7;
    }
}
