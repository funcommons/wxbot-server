package com.wechat.sync.server.subscription.mapper;

import java.time.OffsetDateTime;

/**
 * 队列积压统计的一行（§4 v1.2.1 队列监控）：一棵订阅的各状态投递行数 + 消费者名字。
 * 列别名即字段名（驼峰直配，见 {@code WxSubscriptionDeliveryMapper#selectStatsRows}）；
 * 订阅没有名字（管理员建订阅时可不填）时 name 为 null，消费方自行回退显示 id。
 *
 * @param lastDeliveryAt 最近一次成功投递的时间（没有 DELIVERED 行为 null）
 */
public record DeliveryStatsRow(Long subscriptionId, String name, Integer enabled, String deliveryMode,
                               Long consumerId, String consumerName,
                               long pending, long dispatched, long delivered, long dead, long skipped,
                               OffsetDateTime lastDeliveryAt) {
}
