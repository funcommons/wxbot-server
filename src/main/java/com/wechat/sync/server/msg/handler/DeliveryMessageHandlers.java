package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.common.WxErrorCode;
import com.wechat.sync.server.msg.MessageData;
import com.wechat.sync.server.msg.MessageHandlerRegistry;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.subscription.entity.WxSubscriptionDeliveryEntity;
import com.wechat.sync.server.subscription.service.DeliveryService;
import com.wechat.sync.server.subscription.service.DeliveryVOs.AckItemResult;
import com.wechat.sync.server.subscription.service.DeliveryVOs.DeliveryAckCommand;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * consumer 的投递确认 {@code delivery.report}（MESSAGE_API_DESIGN §5.2 #9，SUBSCRIPTION_DESIGN §4 / §6）。
 * 认领在拉取接口的 {@code delivery} 流。
 *
 * <p>归一化（MESSAGE_API_DESIGN §4.4）：ack / nack 合并为 {@code delivery.report}（{@code outcome} 分派），
 * 批量语义由「每行一条消息、逐条回执」取代——原来一次请求的 10700 部分成功，现在拆成每行各自的
 * 成功或失败码；订阅归属由服务端从投递行反查（请求里不再需要订阅 id），仍是「不属于该消费者 → 10300」。
 *
 * <p>{@code {delivery_id, lease_id, outcome: ack|nack}} → {@code {delivery_id, replayed}}。
 * 复用 {@link DeliveryService#ack} / {@link DeliveryService#nack}（单元素批次）：租约失效 10606、
 * 投递行不存在 10605、同 lease 终态重放幂等成功。
 */
@Component
@RequiredArgsConstructor
public class DeliveryMessageHandlers implements MessageHandlerRegistry.Registrar {

    private final DeliveryService deliveryService;

    @Override
    public void register(MessageHandlerRegistry.Binding binding) {
        binding.on(MessageType.DELIVERY_REPORT, this::report);
    }

    private Object report(MessagePrincipal principal, MessageData data) {
        long deliveryId = data.requiredLong("delivery_id");
        long consumerId = consumerId(principal);
        String leaseId = data.requiredText("lease_id");
        String outcome = data.requiredText("outcome");
        // 订阅归属从投递行反查：行不存在 → 10605（同 requireDelivery）；不属于该消费者 → 10300
        WxSubscriptionDeliveryEntity row = deliveryService.getDelivery(deliveryId);
        if (row.getConsumerId() == null || row.getConsumerId() != consumerId) {
            throw new ApiException(ApiCode.FORBIDDEN, "投递行不属于该消费者: " + deliveryId);
        }
        List<AckItemResult> results = switch (outcome) {
            case "ack" -> deliveryService.ack(row.getSubscriptionId(), consumerId,
                    List.of(new DeliveryAckCommand(deliveryId, leaseId)));
            case "nack" -> deliveryService.nack(row.getSubscriptionId(), consumerId,
                    List.of(new DeliveryAckCommand(deliveryId, leaseId)));
            default -> throw HandlerSupport.invalid("outcome", "outcome 只允许 ack | nack", outcome);
        };
        AckItemResult result = results.get(0);
        if (!result.success()) {
            // 原 10700 部分成功里的逐条失败，在这里成为这一条回执自己的失败码
            throw new ApiException(WxErrorCode.DELIVERY_LEASE_LOST, result.error());
        }
        return Map.of("delivery_id", String.valueOf(result.deliveryId()), "replayed", result.replayed());
    }

    /** consumer 主体的稳定标识就是 consumer_id（{@link MessagePrincipal#subject()}）。 */
    private static long consumerId(MessagePrincipal principal) {
        try {
            return Long.parseLong(principal.subject());
        } catch (NumberFormatException e) {
            throw new ApiException(ApiCode.FORBIDDEN, "consumer 主体标识非法");
        }
    }
}
