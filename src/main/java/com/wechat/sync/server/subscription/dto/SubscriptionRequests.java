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

    /** {@code subscription.update} 入参：null = 不改；刻意不含 filter（订阅条件不可变，§2.2）。 */
    public record SubscriptionUpdateRequest(Integer enabled, String webhookUrl, String orderMode,
                                            Integer visibleSeconds, Integer maxAttempts,
                                            Integer backoffBaseSeconds) {
    }

    /** {@code subscription.create} 回执：already_exists=true 时 subscription 为既有行（重复订阅幂等，不报错）。 */
    public record SubscriptionCreateVO(SubscriptionVO subscription, boolean alreadyExists) {
    }
}
