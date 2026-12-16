package com.wechat.sync.server.subscription.dto;

import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.SubscriptionVO;

import java.util.Map;

/**
 * 订阅域管理类消息的入参 / 回执记录集（SUBSCRIPTION_DESIGN §2 / §4 / §7）。字段驼峰，线上由
 * framework4j-web 全局转 snake_case。{@code consumer_id} / {@code subscription_id} 这类原路径参数
 * 在消息里是 data 的普通字段，随记录一起绑定后由处理器解析（非数字 → 10102）。
 */
public final class SubscriptionRequests {

    private SubscriptionRequests() {
    }

    /** {@code consumer.create} 入参：enablePoll / enableWebhook 声明要哪几把凭据（缺省各 true）。 */
    public record ConsumerCreateRequest(String name, Boolean enablePoll, Boolean enableWebhook,
                                        String webhookUrl, String remark) {
    }

    /** {@code subscription.create} 入参（filter 为任意 JSON 对象，校验在 SubscriptionFilter.normalize）。 */
    public record SubscriptionCreateRequest(String consumerId, String name,
                                            Map<String, Object> filter,
                                            String deliveryMode, String webhookUrl,
                                            String orderMode, Integer visibleSeconds,
                                            Integer maxAttempts, Integer backoffBaseSeconds) {
    }

    /**
     * {@code subscription.update} 入参：null = 不改。v1.2.0 起可以改名称（{@code name}，空串 = 清掉）、
     * 改条件（{@code filter}，整份替换）、换投递形式（{@code deliveryMode}）——管理台的「编辑订阅」；
     * v1.1 及以前这三项不可改（改条件 = 删旧建新）。消费者不可换：投递行上的 consumer_id 是入队时的快照。
     * {@code webhookUrl} 给空串 = 清掉订阅级地址、回落消费者的地址（v1.2.0；v1.1 空串等于没给）。
     */
    public record SubscriptionUpdateRequest(String name, Map<String, Object> filter, String deliveryMode,
                                            Integer enabled, String webhookUrl, String orderMode,
                                            Integer visibleSeconds, Integer maxAttempts,
                                            Integer backoffBaseSeconds) {
    }

    /** {@code subscription.create} 回执：already_exists=true 时 subscription 为既有行（重复订阅幂等，不报错）。 */
    public record SubscriptionCreateVO(SubscriptionVO subscription, boolean alreadyExists) {
    }

    /**
     * {@code subscription.preview} 入参：一份待预览的条件（不必是已保存的订阅；管理台编辑表单里边填边看）。
     * 缺失 / null = {@code {}}（全部会话）。校验口径与保存完全相同（非法 10604）。
     */
    public record SubscriptionPreviewRequest(Map<String, Object> filter) {
    }
}
