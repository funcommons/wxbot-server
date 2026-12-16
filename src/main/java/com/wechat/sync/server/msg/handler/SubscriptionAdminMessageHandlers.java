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
import com.wechat.sync.server.subscription.dto.SubscriptionRequests.SubscriptionPreviewRequest;
import com.wechat.sync.server.subscription.dto.SubscriptionRequests.SubscriptionUpdateRequest;
import com.wechat.sync.server.subscription.entity.WxSubscriptionEntity;
import com.wechat.sync.server.subscription.service.ConsumerService;
import com.wechat.sync.server.subscription.service.DeliveryService;
import com.wechat.sync.server.subscription.service.SubscriptionPreviewService;
import com.wechat.sync.server.subscription.service.SubscriptionService;
import com.wechat.sync.server.subscription.support.SubPathIds;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * admin 的消费者 / 订阅 / 投递管理（MESSAGE_API_DESIGN §5.3 #27–#37、#50，SUBSCRIPTION_DESIGN §2 / §4 / §7）：
 * 消费者与订阅 CRUD、订阅条件命中预览（{@code subscription.preview}，v1.2.0）、投递列表（死信视图）、
 * DLQ 救济（requeue_dead / redeliver）。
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
    private final SubscriptionPreviewService previewService;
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
                    ? new SubscriptionUpdateRequest(null, null, null, null, null, null, null, null, null) : bound;
            return SubscriptionVO.from(subscriptionService.update(subscriptionId,
                    new SubscriptionService.UpdateCommand(request.name(), request.filter(), request.deliveryMode(),
                            request.enabled(), request.webhookUrl(), request.orderMode(), request.visibleSeconds(),
                            request.maxAttempts(), request.backoffBaseSeconds())));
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
            if (enabled != null && enabled != 0 && enabled != 1) {
                // 与 subscription.update 的 enabled 同一口径：只认 0 / 1（别的值过滤出来恒为空，等于静默失效）
                throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, "enabled 只允许 0/1: " + enabled);
            }
            long page = data.longOr("page", 1);
            long pageSize = data.longOr("page_size", 20);
            PageVO<WxSubscriptionEntity> result = subscriptionService.list(
                    SubPathIds.parseOptional(consumerFilter, "consumer_id"), enabled, data.text("account"), page, pageSize);
            return PageVO.map(result.list(), result.total(), result.page(), result.pageSize(), SubscriptionVO::from);
        });
        // 命中预览（v1.2.0）：一份还没保存的条件现在命中哪些会话。filter 缺失 = {}（全部会话）；
        // 非法条件照 10604 报出来——表单当场看见，不用等保存
        binding.on(MessageType.SUBSCRIPTION_PREVIEW, (principal, data) -> {
            SubscriptionPreviewRequest request = codec.bindOptionalUnvalidated(
                    data.node(), SubscriptionPreviewRequest.class);
            return previewService.preview(request == null ? null : request.filter());
        });

        // ------------------------------------------------------------ 投递（§4 视图与救济）
        binding.on(MessageType.DELIVERY_LIST, (principal, data) -> deliveryService.listDeliveries(
                data.optionalLong("subscription_id"), data.optionalLong("consumer_id"), data.text("status"),
                data.text("account"), data.longOr("page", 1), data.longOr("page_size", 20)));
        binding.on(MessageType.DELIVERY_REQUEUE_DEAD, (principal, data) -> HandlerSupport.single("requeued",
                deliveryService.requeueDeadAsAdmin(id(data, "subscription_id"))));
        binding.on(MessageType.DELIVERY_REDELIVER, (principal, data) -> HandlerSupport.single("delivery_id",
                deliveryService.redeliverAsAdmin(id(data, "delivery_id"))));
        binding.on(MessageType.DELIVERY_SKIP, (principal, data) -> HandlerSupport.single("delivery_id",
                deliveryService.skipAsAdmin(id(data, "delivery_id"))));
        binding.on(MessageType.DELIVERY_SKIP_PENDING, (principal, data) -> HandlerSupport.single("skipped",
                deliveryService.skipAllPendingAsAdmin(id(data, "subscription_id"))));
        binding.on(MessageType.DELIVERY_STATS, (principal, data) -> deliveryService.stats(
                data.optionalLong("consumer_id"), data.optionalLong("subscription_id"), data.text("account")));
    }

    /** 原路径参数：缺失 → 10101；非数字 → 10102（{@link SubPathIds} 的文案）。 */
    private static long id(MessageData data, String field) {
        return SubPathIds.parse(data.requiredText(field), field);
    }
}
