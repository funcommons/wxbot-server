package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.common.PageVO;
import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageData;
import com.wechat.sync.server.msg.MessageHandlerRegistry;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.SubscriptionVO;
import com.wechat.sync.server.subscription.dto.SubscriptionRequests.ConsumerCreateRequest;
import com.wechat.sync.server.subscription.dto.SubscriptionRequests.SubscriptionCreateRequest;
import com.wechat.sync.server.subscription.dto.SubscriptionRequests.SubscriptionCreateVO;
import com.wechat.sync.server.subscription.dto.SubscriptionRequests.SubscriptionUpdateRequest;
import com.wechat.sync.server.subscription.entity.WxSubscriptionEntity;
import com.wechat.sync.server.subscription.service.ConsumerService;
import com.wechat.sync.server.subscription.service.DeliveryService;
import com.wechat.sync.server.subscription.service.SubscriptionService;
import com.wechat.sync.server.subscription.support.SubPathIds;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * admin 的消费者 / 订阅 / 投递管理（MESSAGE_API_DESIGN §5.3 #27–#37，SUBSCRIPTION_DESIGN §2 / §4 / §7）：
 * 消费者与订阅 CRUD、投递列表（死信视图）、DLQ 救济（requeue_dead / redeliver）。
 *
 * <p>明文凭据只在 {@code consumer.create} 的回执出现一次，列表 / 详情 VO 无任何凭据明文或哈希。
 * 救济操作由服务层把行自带的 consumer_id 回填给状态机做归属校验（admin 可信，校验保留以复用同一路径）。
 *
 * <p>归一化（MESSAGE_API_DESIGN §4.4）：原路径参数（{@code consumer_id} / {@code subscription_id} /
 * {@code delivery_id}）并入 {@code data}，缺失 → 10101、非数字 → 10102；裸标量响应包成
 * {@code {requeued}} / {@code {delivery_id}}。
 */
@Component
@RequiredArgsConstructor
public class SubscriptionAdminMessageHandlers implements MessageHandlerRegistry.Registrar {

    private final ConsumerService consumerService;
    private final SubscriptionService subscriptionService;
    private final DeliveryService deliveryService;
    private final MessageCodec codec;

    @Override
    public void register(MessageHandlerRegistry.Binding binding) {
        // ------------------------------------------------------------ 消费者（§2.1）
        binding.on(MessageType.CONSUMER_CREATE, (principal, data) -> {
            ConsumerCreateRequest request = data.bind(ConsumerCreateRequest.class);
            return consumerService.create(request.name(), request.enablePoll(), request.enableWebhook(),
                    request.webhookUrl(), request.remark());
        });
        binding.on(MessageType.CONSUMER_LIST, (principal, data) ->
                consumerService.list(data.longOr("page", 1), data.longOr("page_size", 20)));
        binding.on(MessageType.CONSUMER_DELETE, (principal, data) -> {
            consumerService.delete(id(data, "consumer_id"));
            return null;
        });

        // ------------------------------------------------------------ 订阅（§2.2）
        binding.on(MessageType.SUBSCRIPTION_CREATE, (principal, data) -> {
            SubscriptionCreateRequest request = data.bind(SubscriptionCreateRequest.class);
            SubscriptionService.CreateResult result = subscriptionService.create(new SubscriptionService.CreateCommand(
                    SubPathIds.parse(request.consumerId(), "consumer_id"), request.name(), request.filter(),
                    request.deliveryMode(), request.webhookUrl(), request.orderMode(), request.visibleSeconds(),
                    request.maxAttempts(), request.backoffBaseSeconds()));
            return new SubscriptionCreateVO(SubscriptionVO.from(result.subscription()), result.alreadyExists());
        });
        binding.on(MessageType.SUBSCRIPTION_UPDATE, (principal, data) -> {
            long subscriptionId = id(data, "subscription_id");
            SubscriptionUpdateRequest bound = codec.bindOptionalUnvalidated(
                    HandlerSupport.without(data, "subscription_id"), SubscriptionUpdateRequest.class);
            SubscriptionUpdateRequest request = bound == null
                    ? new SubscriptionUpdateRequest(null, null, null, null, null, null) : bound;
            return SubscriptionVO.from(subscriptionService.update(subscriptionId,
                    new SubscriptionService.UpdateCommand(request.enabled(), request.webhookUrl(),
                            request.orderMode(), request.visibleSeconds(), request.maxAttempts(),
                            request.backoffBaseSeconds())));
        });
        binding.on(MessageType.SUBSCRIPTION_DELETE, (principal, data) -> {
            subscriptionService.delete(id(data, "subscription_id"));
            return null;
        });
        binding.on(MessageType.SUBSCRIPTION_GET, (principal, data) ->
                SubscriptionVO.from(subscriptionService.get(id(data, "subscription_id"))));
        binding.on(MessageType.SUBSCRIPTION_LIST, (principal, data) -> {
            String consumerFilter = data.text("consumer_id");
            Integer enabled = data.optionalInt("enabled");
            long page = data.longOr("page", 1);
            long pageSize = data.longOr("page_size", 20);
            PageVO<WxSubscriptionEntity> result = subscriptionService.list(
                    SubPathIds.parseOptional(consumerFilter, "consumer_id"), page, pageSize);
            return PageVO.map(result.list(), result.total(), result.page(), result.pageSize(), SubscriptionVO::from);
        });

        // ------------------------------------------------------------ 投递（§4 视图与救济）
        binding.on(MessageType.DELIVERY_LIST, (principal, data) -> deliveryService.listDeliveries(
                id(data, "subscription_id"), data.text("status"),
                data.longOr("page", 1), data.longOr("page_size", 20)));
        binding.on(MessageType.DELIVERY_REQUEUE_DEAD, (principal, data) -> HandlerSupport.single("requeued",
                deliveryService.requeueDeadAsAdmin(id(data, "subscription_id"))));
        binding.on(MessageType.DELIVERY_REDELIVER, (principal, data) -> HandlerSupport.single("delivery_id",
                deliveryService.redeliverAsAdmin(id(data, "delivery_id"))));
    }

    /** 原路径参数：缺失 → 10101；非数字 → 10102（{@link SubPathIds} 的文案）。 */
    private static long id(MessageData data, String field) {
        return SubPathIds.parse(data.requiredText(field), field);
    }
}
