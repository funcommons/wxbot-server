package com.wechat.sync.server.subscription.dto;

import com.wechat.sync.server.subscription.entity.WxConsumerEntity;
import com.wechat.sync.server.subscription.entity.WxSubscriptionDeliveryEntity;
import com.wechat.sync.server.subscription.entity.WxSubscriptionEntity;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 订阅域管理端 VO 集（SUBSCRIPTION_DESIGN §2.1/§2.2 + T10-6）。
 *
 * <p>ID 出参一律 Long（框架 Jackson 全局 Long→String，mc-api-spec ID String 口径）。
 * <b>凭据哈希永不回显</b>（tokenHash/secretHash 不进任何 VO）——明文只在创建响应出现一次
 * （{@link ConsumerCreatedVO}，reg-code「只此一次」先例）；列表 VO 只带「是否已启用」布尔。
 */
public final class SubscriptionAdminVOs {

    private SubscriptionAdminVOs() {
    }

    /**
     * 建消费者响应：{@code pollToken}/{@code webhookSecret} 明文<b>只此一次</b>（按需生成——
     * 未启用的那把为 null）；服务端库存只有 sha256（WEBHOOK 签名密钥口径 = sha256hex(secret)，
     * §5.1 v1.1 补记——消费方拿到明文后自行 sha256 作 HMAC key）。
     */
    public record ConsumerCreatedVO(Long id, String name, String pollToken, String webhookSecret,
                                    String webhookUrl, String remark, OffsetDateTime createdAt) {
        public static ConsumerCreatedVO from(WxConsumerEntity e, String pollToken, String webhookSecret) {
            return new ConsumerCreatedVO(e.getId(), e.getName(), pollToken, webhookSecret,
                    e.getWebhookUrl(), e.getRemark(), e.getCreatedAt());
        }
    }

    /** 消费者列表/详情 VO：无任何凭据明文或哈希，仅「是否已配置」布尔（审计视图口径）。 */
    public record ConsumerVO(Long id, String name, boolean pollEnabled, boolean webhookEnabled,
                             String webhookUrl, String remark, OffsetDateTime createdAt) {
        public static ConsumerVO from(WxConsumerEntity e) {
            return new ConsumerVO(e.getId(), e.getName(),
                    e.getTokenHash() != null && !e.getTokenHash().isBlank(),
                    e.getSecretHash() != null && !e.getSecretHash().isBlank(),
                    e.getWebhookUrl(), e.getRemark(), e.getCreatedAt());
        }
    }

    /** 订阅管理 VO：{@code filter} 为规范化 JSONB 的<b>文本原样</b>（admin 审计视图，不做二次解析）。 */
    public record SubscriptionVO(Long id, Long consumerId, String name, String filter, String filterHash,
                                 String deliveryMode, String webhookUrl, String orderMode,
                                 Integer visibleSeconds, Integer maxAttempts, Integer backoffBaseSeconds,
                                 Integer enabled, OffsetDateTime createdAt) {
        public static SubscriptionVO from(WxSubscriptionEntity e) {
            return new SubscriptionVO(e.getId(), e.getConsumerId(), e.getName(), e.getFilter(),
                    e.getFilterHash(), e.getDeliveryMode(), e.getWebhookUrl(), e.getOrderMode(),
                    e.getVisibleSeconds(), e.getMaxAttempts(), e.getBackoffBaseSeconds(),
                    e.getEnabled(), e.getCreatedAt());
        }
    }

    /**
     * {@code subscription.preview} 回执（v1.2.0）：一份会话范围条件现在命中哪些会话。
     * 计数用 int（线上是数值）。
     *
     * @param scoped    条件里有没有会话范围（chats / groups / contacts）；没有 = 全部会话，{@code list} 为空
     * @param total     命中的会话总数（没设范围时 = 库里已知的会话总数）
     * @param truncated 命中数超过回执上限，{@code list} 只是前面一部分
     * @param list      命中的会话（上限见 SubscriptionPreviewService.LIMIT），按命中的那一类、再按名称排
     */
    public record SubscriptionPreviewVO(boolean scoped, int total, boolean truncated, List<ChatPreviewVO> list) {
    }

    /**
     * 命中预览里的一个会话：显示名给管理台直接展示（备注 → 名字 → 用户名），没有的名字 / 备注为 null。
     *
     * @param matchedBy 被范围里的哪一类命中：{@code chats} / {@code groups} / {@code contacts}
     */
    public record ChatPreviewVO(String username, boolean isGroup, String name, String remark, String matchedBy) {
    }

    /** 投递行管理 VO（§4 死信视图 / §7 可观测 / §6.6.8 订阅记录页）：状态、凭据与退避调度键、失败落库信息。 */
    public record DeliveryRowVO(Long id, Long subscriptionId, Long consumerId, Long messageId,
                                String status, Integer attempts, Integer maxAttempts,
                                Integer leaseSeconds, String leaseId, OffsetDateTime nextAttemptAt,
                                Integer responseCode, String error, OffsetDateTime deliveredAt,
                                OffsetDateTime createdAt,
                                /** v1.2.1 展示字段（管理端列表就地回填，不另发查询）：订阅名 / 消费者名，认不出为 null */
                                String subscriptionName, String consumerName,
                                /** 消息摘要（队列里积的是哪条消息；原消息已删为 null） */
                                MessageDigestVO message,
                                /** 消息来源的内部账号（按账号排序、去重；消息已删或无来源时为空列表） */
                                List<String> sourceAccounts) {
        public DeliveryRowVO {
            sourceAccounts = sourceAccounts == null ? List.of() : List.copyOf(sourceAccounts);
        }

        public static DeliveryRowVO from(WxSubscriptionDeliveryEntity e) {
            return new DeliveryRowVO(e.getId(), e.getSubscriptionId(), e.getConsumerId(), e.getMessageId(),
                    e.getStatus(), e.getAttempts(), e.getMaxAttempts(), e.getLeaseSeconds(), e.getLeaseId(),
                    e.getNextAttemptAt(), e.getResponseCode(), e.getError(), e.getDeliveredAt(),
                    e.getCreatedAt(), null, null, null, List.of());
        }

        /** 旧展示回填入口：不重新给来源时保留当前列表（旧 from() 上即为空）。 */
        public DeliveryRowVO withDisplay(String subscriptionName, String consumerName, MessageDigestVO message) {
            return withDisplay(subscriptionName, consumerName, message, sourceAccounts);
        }

        /** 带展示字段的完整形态（管理端列表用；见 {@code DeliveryService#listDeliveries}）。 */
        public DeliveryRowVO withDisplay(String subscriptionName, String consumerName, MessageDigestVO message,
                                         List<String> sourceAccounts) {
            return new DeliveryRowVO(id, subscriptionId, consumerId, messageId, status, attempts, maxAttempts,
                    leaseSeconds, leaseId, nextAttemptAt, responseCode, error, deliveredAt, createdAt,
                    subscriptionName, consumerName, message, sourceAccounts);
        }
    }

    /**
     * 投递行带的消息摘要（§6.6.8）：队列里积的是哪条消息，一眼可辨（聊天 + 类型 + 发送者 + 正文预览）。
     * 正文截到 120 字符（只是预览，全文走 message.get）；原消息已被清理时整个摘要为 null。
     */
    public record MessageDigestVO(Long id, String chatUsername, Boolean isGroup, String typeName,
                                  String senderUsername, String body, OffsetDateTime createTime) {
    }

    /** 队列积压统计 · 总计（§6.6.8）：filters 范围内各状态的行数 + 最老待投递的入队时间。 */
    public record DeliveryStatsTotalsVO(long pending, long dispatched, long delivered, long dead, long skipped,
                                        OffsetDateTime oldestPendingAt) {
    }

    /** 队列积压统计 · 一棵订阅（§6.6.8）：各状态行数；没有名字的订阅 name 为 null（消费方回退显示 id）。 */
    public record DeliveryStatsSubVO(Long subscriptionId, String name, Integer enabled, String deliveryMode,
                                     Long consumerId, String consumerName,
                                     long pending, long dispatched, long delivered, long dead, long skipped,
                                     OffsetDateTime lastDeliveryAt) {
    }

    /** 队列积压统计（§6.6.8，{@code delivery.stats} 回执）：总计 + 按订阅分组（PENDING 降序，最多 500 棵）。 */
    public record DeliveryStatsVO(DeliveryStatsTotalsVO totals,
                                  java.util.List<DeliveryStatsSubVO> subscriptions) {
    }
}
