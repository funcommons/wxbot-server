package com.wechat.sync.server.msg.pull;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageEnvelope;
import com.wechat.sync.server.msg.MessageIds;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageStream;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.subscription.service.DeliveryService;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code delivery} 流：consumer 认领投递（一次覆盖同一消费者的多个 POLL 订阅）。
 *
 * <p>取件即认领（可见性租约、attempts +1、每行独立 lease_id），一次可覆盖该消费者的多个订阅；
 * 每条认领结果包成一个 {@code delivery.dispatch} 下发——用绝对时间 {@code lease_until}
 * 代替现状的 {@code visibility_seconds}，其余字段与 POLL 拉取响应同形。
 */
@Component
@RequiredArgsConstructor
public class DeliveryPullStream implements PullStream {

    private final DeliveryService deliveryService;
    private final MessageCodec codec;

    @Override
    public MessageStream stream() {
        return MessageStream.DELIVERY;
    }

    @Override
    public PullBatch fetch(MessagePrincipal principal, PullRequest request) {
        long consumerId = consumerId(principal);
        List<Long> subscriptionIds = request.subscriptionIds();
        List<DeliveryService.MultiPullItem> items =
                deliveryService.pullMulti(consumerId, subscriptionIds, request.limit());
        if (items.isEmpty()) {
            return PullBatch.empty();
        }
        List<MessageEnvelope> messages = new ArrayList<>(items.size());
        for (DeliveryService.MultiPullItem item : items) {
            messages.add(dispatch(item));
        }
        boolean hasMore = items.size() >= request.limit()
                && deliveryService.hasDuePending(consumerId, subscriptionIds);
        return new PullBatch(messages, null, hasMore);
    }

    @Override
    public List<String> signalKeys(MessagePrincipal principal, PullRequest request) {
        return List.of(PullWaiter.deliveryKey(consumerId(principal)));
    }

    private MessageEnvelope dispatch(DeliveryService.MultiPullItem item) {
        ObjectNode data = codec.object();
        data.put("delivery_id", String.valueOf(item.deliveryId()));
        data.put("subscription_id", String.valueOf(item.subscriptionId()));
        data.put("lease_id", item.leaseId());
        if (item.leaseUntil() != null) {
            data.put("lease_until", codec.toJson(item.leaseUntil()).asText());
        }
        data.put("attempt", item.attempt());
        data.set("message", codec.toJson(item.message()));
        return MessageEnvelope.dispatch(MessageIds.dispatch(), MessageType.DELIVERY_DISPATCH,
                String.valueOf(System.currentTimeMillis()), null, null, data);
    }

    private static long consumerId(MessagePrincipal principal) {
        try {
            return Long.parseLong(principal.subject());
        } catch (NumberFormatException e) {
            throw new ApiException(ApiCode.FORBIDDEN, "consumer 主体标识非法");
        }
    }
}
