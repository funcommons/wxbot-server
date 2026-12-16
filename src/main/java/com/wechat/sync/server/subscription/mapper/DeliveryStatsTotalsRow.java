package com.wechat.sync.server.subscription.mapper;

import java.time.OffsetDateTime;

/**
 * 队列积压统计的总计行（§4 v1.2.1 队列监控）：filters 范围内各状态的投递行数。
 * 空表也返回一行全 0（聚合无 GROUP BY 的口径）；oldestPendingAt 为 null 表示范围内没有待投递。
 */
public record DeliveryStatsTotalsRow(long pending, long dispatched, long delivered, long dead, long skipped,
                                     OffsetDateTime oldestPendingAt) {
}
