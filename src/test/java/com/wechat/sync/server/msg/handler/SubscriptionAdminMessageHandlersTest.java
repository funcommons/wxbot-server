package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.common.PageVO;
import com.wechat.sync.server.msg.MessageHandler;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.ConsumerCreatedVO;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.ConsumerVO;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.DeliveryRowVO;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.SubscriptionVO;
import com.wechat.sync.server.subscription.dto.SubscriptionRequests.SubscriptionCreateVO;
import com.wechat.sync.server.subscription.entity.WxSubscriptionEntity;
import com.wechat.sync.server.subscription.service.ConsumerService;
import com.wechat.sync.server.subscription.service.DeliveryService;
import com.wechat.sync.server.subscription.service.SubscriptionService;
import fun.commons.framework4j.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * admin 的消费者 / 订阅 / 投递管理处理器单测（原 {@code SubscriptionControllersTest} 的 admin 段搬过来）：
 * 明文凭据只在 {@code consumer.create} 的回执出现一次（列表 VO 无任何凭据形态字段）、
 * {@code subscription.create} 的 CreateCommand 九件与 {@code already_exists} 包装、SSRF 10607 透传、
 * 原 PUT 入口的次序（非数字 id → 10102 先于 service；空载荷交给 service 拒 10101）、
 * 救济操作的裸标量响应包成 {@code {requeued}} / {@code {delivery_id}}。
 * 投递列表的六件套分页与状态闭集、死信重排的 consumerId 回填已下沉到 {@code DeliveryService}
 * （见 {@code DeliveryServiceTest}）。
 */
@ExtendWith(MockitoExtension.class)
class SubscriptionAdminMessageHandlersTest extends HandlerTestSupport {

    private static final long CONSUMER_ID = 7L;
    private static final long SUB_ID = 5L;

    @Mock private ConsumerService consumerService;
    @Mock private SubscriptionService subscriptionService;
    @Mock private DeliveryService deliveryService;

    private Map<MessageType, MessageHandler> handlers;

    @BeforeEach
    void setUp() {
        handlers = registered(new SubscriptionAdminMessageHandlers(consumerService, subscriptionService,
                deliveryService, codec));
    }

    private Object handle(MessageType type, String json) throws Exception {
        return handlers.get(type).handle(admin(), data(json));
    }

    // ------------------------------------------------------------ 消费者

    @Test
    void consumerCreateReturnsThePlaintextCredentialsOnceAndListVoNeverCarriesThem() throws Exception {
        ConsumerCreatedVO created = new ConsumerCreatedVO(11L, "bi-系统", "poll-tok-plain", null, null, "备注", null);
        given(consumerService.create("bi-系统", true, false, null, "备注")).willReturn(created);

        assertThat(handle(MessageType.CONSUMER_CREATE, "{\"name\":\"bi-系统\",\"enable_poll\":true,"
                + "\"enable_webhook\":false,\"remark\":\"备注\"}"))
                .as("POLL token 明文只此一次")
                .isSameAs(created);

        // 结构性锚：列表 VO 的组件集里不允许出现任何凭据形态字段（明文或哈希都不可出参）
        List<String> components = java.util.Arrays.stream(ConsumerVO.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName).toList();
        assertThat(components).contains("id", "name");
        assertThat(components).noneMatch(n -> n.toLowerCase().contains("token")
                || n.toLowerCase().contains("secret") || n.toLowerCase().contains("hash"));
    }

    @Test
    void consumerListAndDeleteForwardTheirArguments() throws Exception {
        PageVO<ConsumerVO> page = new PageVO<>(List.of(new ConsumerVO(11L, "bi-系统", true, false, null, null, null)),
                1, 1, 20, false);
        given(consumerService.list(1L, 20L)).willReturn(page);
        assertThat(handle(MessageType.CONSUMER_LIST, "{}")).isSameAs(page);

        assertThat(handle(MessageType.CONSUMER_DELETE, "{\"consumer_id\":\"7\"}")).isNull();
        verify(consumerService).delete(CONSUMER_ID);
    }

    @Test
    void consumerAndSubscriptionIdsKeepTheMissing10101AndGarbage10102Codes() {
        for (MessageType type : List.of(MessageType.CONSUMER_DELETE)) {
            assertThatThrownBy(() -> handle(type, "{}"))
                    .as("%s：consumer_id 缺失".formatted(type))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
            assertThatThrownBy(() -> handle(type, "{\"consumer_id\":\"abc\"}"))
                    .as("%s：consumer_id 非数字".formatted(type))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getCode()).isEqualTo(10102);
                        assertThat(e.getMessage()).isEqualTo("consumer_id 必须是数字: abc");
                    });
        }
        for (MessageType type : List.of(MessageType.SUBSCRIPTION_GET, MessageType.SUBSCRIPTION_UPDATE,
                MessageType.SUBSCRIPTION_DELETE, MessageType.DELIVERY_LIST, MessageType.DELIVERY_REQUEUE_DEAD)) {
            assertThatThrownBy(() -> handle(type, "{}"))
                    .as("%s：subscription_id 缺失".formatted(type))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
            assertThatThrownBy(() -> handle(type, "{\"subscription_id\":\"abc\"}"))
                    .as("%s：subscription_id 非数字".formatted(type))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
        }
        assertThatThrownBy(() -> handle(MessageType.DELIVERY_REDELIVER, "{}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
        verifyNoInteractions(consumerService, subscriptionService, deliveryService);
    }

    // ------------------------------------------------------------ 订阅

    private WxSubscriptionEntity subscriptionEntity() {
        WxSubscriptionEntity s = new WxSubscriptionEntity();
        s.setId(SUB_ID);
        s.setConsumerId(CONSUMER_ID);
        s.setName("群消息");
        s.setDeliveryMode("POLL");
        s.setOrderMode("PARALLEL");
        s.setVisibleSeconds(60);
        s.setMaxAttempts(8);
        s.setBackoffBaseSeconds(30);
        s.setEnabled(1);
        return s;
    }

    @Test
    void subscriptionCreateForwardsTheCommandAndWrapsAlreadyExists() throws Exception {
        Map<String, Object> filter = Map.of("chats", List.of("123@chatroom"), "type_codes", List.of("1"));
        WxSubscriptionEntity entity = subscriptionEntity();
        given(subscriptionService.create(any())).willReturn(new SubscriptionService.CreateResult(entity, true));

        Object result = handle(MessageType.SUBSCRIPTION_CREATE, "{\"consumer_id\":\"7\",\"name\":\"群消息\","
                + "\"filter\":{\"chats\":[\"123@chatroom\"],\"type_codes\":[\"1\"]},\"delivery_mode\":\"POLL\"}");

        assertThat(result).as("already_exists=true 也是成功回执")
                .isEqualTo(new SubscriptionCreateVO(SubscriptionVO.from(entity), true));
        ArgumentCaptor<SubscriptionService.CreateCommand> captor = ArgumentCaptor.forClass(SubscriptionService.CreateCommand.class);
        verify(subscriptionService).create(captor.capture());
        SubscriptionService.CreateCommand command = captor.getValue();
        assertThat(command.consumerId()).as("原路径参数：String → long").isEqualTo(CONSUMER_ID);
        assertThat(command.name()).isEqualTo("群消息");
        assertThat(command.filter()).isEqualTo(filter);
        assertThat(command.deliveryMode()).isEqualTo("POLL");
        assertThat(command.webhookUrl()).as("POLL 订阅不强制 webhook_url").isNull();
        assertThat(command.orderMode()).as("缺省值由 service 补（PARALLEL / 60s …）").isNull();
    }

    /** SSRF 接线在 service.create（录入时校验，§5.4）——处理器只透传 10607。 */
    @Test
    void subscriptionCreatePropagatesTheSsrfRejection() {
        given(subscriptionService.create(any()))
                .willThrow(new ApiException(10607, "webhook_url 非法: ssrf blocked http://127.0.0.1/x"));

        assertThatThrownBy(() -> handle(MessageType.SUBSCRIPTION_CREATE, "{\"consumer_id\":\"7\",\"name\":\"w\","
                + "\"delivery_mode\":\"WEBHOOK\",\"webhook_url\":\"http://127.0.0.1/x\"}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10607));
    }

    @Test
    void subscriptionCreateRejectsAGarbageConsumerIdBeforeTheService() {
        assertThatThrownBy(() -> handle(MessageType.SUBSCRIPTION_CREATE, "{\"consumer_id\":\"abc\",\"name\":\"w\"}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
        verifyNoInteractions(subscriptionService);
    }

    @Test
    void subscriptionUpdateForwardsTheMutableFieldsOnly() throws Exception {
        given(subscriptionService.update(SUB_ID,
                new SubscriptionService.UpdateCommand(null, "https://example.com/hook", "SEQUENTIAL", 30, 5, 10)))
                .willReturn(subscriptionEntity());

        Object result = handle(MessageType.SUBSCRIPTION_UPDATE, "{\"subscription_id\":\"5\","
                + "\"webhook_url\":\"https://example.com/hook\",\"order_mode\":\"SEQUENTIAL\","
                + "\"visible_seconds\":30,\"max_attempts\":5,\"backoff_base_seconds\":10}");

        assertThat(result).isEqualTo(SubscriptionVO.from(subscriptionEntity()));
        verify(subscriptionService).update(SUB_ID,
                new SubscriptionService.UpdateCommand(null, "https://example.com/hook", "SEQUENTIAL", 30, 5, 10));
    }

    /** 空载荷（全 null）交给 service 拒——「至少一键」的 10101 在 service（TaskServiceAdminTest 同口径）。 */
    @Test
    void subscriptionUpdatePassesAnEmptyBodyThroughToTheService() {
        given(subscriptionService.update(anyLong(), any()))
                .willThrow(new ApiException(10101, "至少提供一个可更新字段"));

        assertThatThrownBy(() -> handle(MessageType.SUBSCRIPTION_UPDATE, "{\"subscription_id\":\"5\"}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
        verify(subscriptionService).update(SUB_ID, new SubscriptionService.UpdateCommand(null, null, null, null, null, null));
    }

    @Test
    void subscriptionGetDeleteAndListForwardTheParsedArguments() throws Exception {
        given(subscriptionService.get(SUB_ID)).willReturn(subscriptionEntity());
        assertThat(handle(MessageType.SUBSCRIPTION_GET, "{\"subscription_id\":\"5\"}"))
                .isEqualTo(SubscriptionVO.from(subscriptionEntity()));

        assertThat(handle(MessageType.SUBSCRIPTION_DELETE, "{\"subscription_id\":5}")).isNull();
        verify(subscriptionService).delete(SUB_ID);

        PageVO<WxSubscriptionEntity> page = new PageVO<>(List.of(subscriptionEntity()), 1, 1, 20, false);
        given(subscriptionService.list(null, 1L, 20L)).willReturn(page);
        given(subscriptionService.list(CONSUMER_ID, 2L, 50L)).willReturn(page);

        Object unfiltered = handle(MessageType.SUBSCRIPTION_LIST, "{}");
        assertThat(pageOf(unfiltered).list()).hasSize(1);
        Object filtered = handle(MessageType.SUBSCRIPTION_LIST,
                "{\"consumer_id\":\"7\",\"page\":2,\"page_size\":50}");
        assertThat(pageOf(filtered).list().get(0).consumerId()).isEqualTo(CONSUMER_ID);
        assertThatThrownBy(() -> handle(MessageType.SUBSCRIPTION_LIST, "{\"consumer_id\":\"abc\"}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));

        // enabled 是可选的整数过滤（0 / 1）：绑不成整数 → 10102
        assertThatThrownBy(() -> handle(MessageType.SUBSCRIPTION_LIST, "{\"enabled\":\"on\"}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
    }

    @SuppressWarnings("unchecked")
    private static PageVO<SubscriptionVO> pageOf(Object result) {
        return (PageVO<SubscriptionVO>) result;
    }

    // ------------------------------------------------------------ 投递视图与救济

    @Test
    void deliveryListForwardsTheStatusFilterAndPaging() throws Exception {
        PageVO<DeliveryRowVO> page = new PageVO<>(List.of(), 0, 1, 20, false);
        given(deliveryService.listDeliveries(SUB_ID, "DEAD", 1L, 20L)).willReturn(page);
        given(deliveryService.listDeliveries(SUB_ID, null, 1L, 20L)).willReturn(page);

        assertThat(handle(MessageType.DELIVERY_LIST, "{\"subscription_id\":\"5\",\"status\":\"DEAD\"}")).isSameAs(page);
        assertThat(handle(MessageType.DELIVERY_LIST, "{\"subscription_id\":\"5\"}"))
                .as("不带 status = 不过滤").isSameAs(page);
    }

    @Test
    void requeueDeadAndRedeliverWrapTheirBareResults() throws Exception {
        given(deliveryService.requeueDeadAsAdmin(SUB_ID)).willReturn(3);
        assertThat(handle(MessageType.DELIVERY_REQUEUE_DEAD, "{\"subscription_id\":\"5\"}"))
                .isEqualTo(Map.of("requeued", 3));

        given(deliveryService.redeliverAsAdmin(33L)).willReturn(33L);
        assertThat(handle(MessageType.DELIVERY_REDELIVER, "{\"delivery_id\":\"33\"}"))
                .as("delivery_id 保持 Long（线上由全局 Long→String 出参）")
                .isEqualTo(Map.of("delivery_id", 33L));
    }
}
