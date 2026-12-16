package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.common.PageVO;
import com.wechat.sync.server.msg.MessageHandler;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.ConsumerCreatedVO;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.ChatPreviewVO;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.ConsumerVO;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.DeliveryRowVO;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.DeliveryStatsTotalsVO;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.DeliveryStatsVO;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.SubscriptionPreviewVO;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.SubscriptionVO;
import com.wechat.sync.server.subscription.dto.SubscriptionRequests.SubscriptionCreateVO;
import com.wechat.sync.server.subscription.entity.WxSubscriptionEntity;
import com.wechat.sync.server.subscription.service.ConsumerService;
import com.wechat.sync.server.subscription.service.DeliveryService;
import com.wechat.sync.server.subscription.service.SubscriptionPreviewService;
import com.wechat.sync.server.subscription.service.SubscriptionService;
import fun.commons.framework4j.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.http.converter.HttpMessageNotReadableException;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * admin 的消费者 / 订阅 / 投递管理处理器单测（原 {@code SubscriptionControllersTest} 的 admin 段搬过来）：
 * 明文凭据只在 {@code consumer.create} 的回执出现一次（列表 VO 无任何凭据形态字段）、
 * {@code subscription.create} 的 CreateCommand 九件与 {@code already_exists} 包装、SSRF 10607 透传、
 * 原 PUT 入口的次序（非数字 id → 10102 先于 service；空载荷交给 service 拒 10101）、
 * 救济操作的裸标量响应包成 {@code {requeued}} / {@code {delivery_id}}；v1.2.0 起 {@code subscription.update}
 * 能带 name / filter / delivery_mode，另有 {@code subscription.preview}（条件原样交给预览服务）。
 * 投递列表的六件套分页与状态闭集、死信重排的 consumerId 回填已下沉到 {@code DeliveryService}
 * （见 {@code DeliveryServiceTest}）。
 */
@ExtendWith(MockitoExtension.class)
class SubscriptionAdminMessageHandlersTest extends HandlerTestSupport {

    private static final long CONSUMER_ID = 7L;
    private static final long SUB_ID = 5L;

    @Mock private ConsumerService consumerService;
    @Mock private SubscriptionService subscriptionService;
    @Mock private SubscriptionPreviewService previewService;
    @Mock private DeliveryService deliveryService;

    private Map<MessageType, MessageHandler> handlers;

    @BeforeEach
    void setUp() {
        handlers = registered(new SubscriptionAdminMessageHandlers(consumerService, subscriptionService,
                previewService, deliveryService, codec));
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
        //（DELIVERY_LIST 的 subscription_id 自 v1.2.1 起可选——见 deliveryListForwardsTheStatusFilterAndPaging）
        for (MessageType type : List.of(MessageType.SUBSCRIPTION_GET, MessageType.SUBSCRIPTION_UPDATE,
                MessageType.SUBSCRIPTION_DELETE, MessageType.DELIVERY_REQUEUE_DEAD,
                MessageType.DELIVERY_SKIP_PENDING)) {
            assertThatThrownBy(() -> handle(type, "{}"))
                    .as("%s：subscription_id 缺失".formatted(type))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
            assertThatThrownBy(() -> handle(type, "{\"subscription_id\":\"abc\"}"))
                    .as("%s：subscription_id 非数字".formatted(type))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
        }
        assertThatThrownBy(() -> handle(MessageType.DELIVERY_REDELIVER, "{}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
        assertThatThrownBy(() -> handle(MessageType.DELIVERY_SKIP, "{}"))
                .as("delivery_id 缺失").isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getCode()).isEqualTo(10101));
        assertThatThrownBy(() -> handle(MessageType.DELIVERY_SKIP, "{\"delivery_id\":\"abc\"}"))
                .as("delivery_id 非数字").isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getCode()).isEqualTo(10102));
        verifyNoInteractions(consumerService, subscriptionService, previewService, deliveryService);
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
    void subscriptionUpdateForwardsNameFilterAndDeliveryModeAlongsideTheV11Fields() throws Exception {
        // v1.2.0：编辑订阅 = 改名称 / 改条件 / 换投递形式，加上 v1.1 就能改的那几项，一次请求全带到 service
        Map<String, Object> filter = Map.of("groups", List.of(Map.of("name", "包邮*")));
        SubscriptionService.UpdateCommand command = new SubscriptionService.UpdateCommand("群消息·改", filter,
                "WEBHOOK", 0, "https://example.com/hook", "STRICT_FIFO", 30, 5, 10);
        given(subscriptionService.update(SUB_ID, command)).willReturn(subscriptionEntity());

        Object result = handle(MessageType.SUBSCRIPTION_UPDATE, "{\"subscription_id\":\"5\",\"name\":\"群消息·改\","
                + "\"filter\":{\"groups\":[{\"name\":\"包邮*\"}]},\"delivery_mode\":\"WEBHOOK\",\"enabled\":0,"
                + "\"webhook_url\":\"https://example.com/hook\",\"order_mode\":\"STRICT_FIFO\","
                + "\"visible_seconds\":30,\"max_attempts\":5,\"backoff_base_seconds\":10}");

        assertThat(result).isEqualTo(SubscriptionVO.from(subscriptionEntity()));
        verify(subscriptionService).update(SUB_ID, command);
    }

    /** 没给的字段是 null = 不改（名称、条件、投递形式都留在原地）。 */
    @Test
    void subscriptionUpdateLeavesUnsentFieldsNull() throws Exception {
        given(subscriptionService.update(SUB_ID, new SubscriptionService.UpdateCommand(null, null, null,
                null, "https://example.com/hook", null, null, null, null))).willReturn(subscriptionEntity());

        handle(MessageType.SUBSCRIPTION_UPDATE,
                "{\"subscription_id\":\"5\",\"webhook_url\":\"https://example.com/hook\"}");

        verify(subscriptionService).update(SUB_ID, new SubscriptionService.UpdateCommand(null, null, null,
                null, "https://example.com/hook", null, null, null, null));
    }

    /** 空载荷（全 null）交给 service 拒——「至少一键」的 10101 在 service（TaskServiceAdminTest 同口径）。 */
    @Test
    void subscriptionUpdatePassesAnEmptyBodyThroughToTheService() {
        given(subscriptionService.update(anyLong(), any()))
                .willThrow(new ApiException(10101, "至少提供一个可更新字段"));

        assertThatThrownBy(() -> handle(MessageType.SUBSCRIPTION_UPDATE, "{\"subscription_id\":\"5\"}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
        verify(subscriptionService).update(SUB_ID,
                new SubscriptionService.UpdateCommand(null, null, null, null, null, null, null, null, null));
    }

    // ------------------------------------------------------------ 订阅条件命中预览（v1.2.0）

    @Test
    void subscriptionPreviewHandsTheFilterToThePreviewService() throws Exception {
        Map<String, Object> filter = Map.of("groups", List.of(Map.of("name", "包邮*")));
        SubscriptionPreviewVO vo = new SubscriptionPreviewVO(true, 2, false,
                List.of(new ChatPreviewVO("123@chatroom", true, "包邮交流群", "客户", "groups")));
        given(previewService.preview(filter)).willReturn(vo);

        Object result = handle(MessageType.SUBSCRIPTION_PREVIEW,
                "{\"filter\":{\"groups\":[{\"name\":\"包邮*\"}]}}");

        assertThat(result).as("回执就是预览服务的结果（scoped / total / truncated / list）").isSameAs(vo);
        verify(previewService).preview(filter);
    }

    @Test
    void subscriptionPreviewWithoutFilterMeansUnscoped() throws Exception {
        handle(MessageType.SUBSCRIPTION_PREVIEW, "{}");
        handle(MessageType.SUBSCRIPTION_PREVIEW, "{\"filter\":null}");
        handle(MessageType.SUBSCRIPTION_PREVIEW, null);

        verify(previewService, times(3)).preview(null);
    }

    @Test
    void subscriptionPreviewRejectsANonObjectFilterAtBinding() {
        assertThatThrownBy(() -> handle(MessageType.SUBSCRIPTION_PREVIEW, "{\"filter\":\"包邮*\"}"))
                .as("filter 不是对象：绑定层就拒（与 subscription.create 同口径）")
                .isInstanceOf(HttpMessageNotReadableException.class);
        verifyNoInteractions(previewService);
    }

    @Test
    void subscriptionGetDeleteAndListForwardTheParsedArguments() throws Exception {
        given(subscriptionService.get(SUB_ID)).willReturn(subscriptionEntity());
        assertThat(handle(MessageType.SUBSCRIPTION_GET, "{\"subscription_id\":\"5\"}"))
                .isEqualTo(SubscriptionVO.from(subscriptionEntity()));

        assertThat(handle(MessageType.SUBSCRIPTION_DELETE, "{\"subscription_id\":5}")).isNull();
        verify(subscriptionService).delete(SUB_ID);

        PageVO<WxSubscriptionEntity> page = new PageVO<>(List.of(subscriptionEntity()), 1, 1, 20, false);
        given(subscriptionService.list(null, null, null, 1L, 20L)).willReturn(page);
        given(subscriptionService.list(CONSUMER_ID, null, "wxid_a", 2L, 50L)).willReturn(page);
        given(subscriptionService.list(null, 0, null, 1L, 20L)).willReturn(page);

        Object unfiltered = handle(MessageType.SUBSCRIPTION_LIST, "{}");
        assertThat(pageOf(unfiltered).list()).hasSize(1);
        Object filtered = handle(MessageType.SUBSCRIPTION_LIST,
                "{\"consumer_id\":\"7\",\"account\":\"wxid_a\",\"page\":2,\"page_size\":50}");
        assertThat(pageOf(filtered).list().get(0).consumerId()).isEqualTo(CONSUMER_ID);
        verify(subscriptionService).list(CONSUMER_ID, null, "wxid_a", 2L, 50L);
        assertThatThrownBy(() -> handle(MessageType.SUBSCRIPTION_LIST, "{\"consumer_id\":\"abc\"}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));

        // enabled 是可选的整数过滤（0 / 1），要真的传到服务层（v1.2.0 之前读了没传，带上等于没带）
        assertThat(pageOf(handle(MessageType.SUBSCRIPTION_LIST, "{\"enabled\":0}")).list()).hasSize(1);
        // 绑不成整数 → 10102；不是 0 / 1 → 10102（否则过滤出来恒为空，等于静默失效）
        assertThatThrownBy(() -> handle(MessageType.SUBSCRIPTION_LIST, "{\"enabled\":\"on\"}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
        assertThatThrownBy(() -> handle(MessageType.SUBSCRIPTION_LIST, "{\"enabled\":2}"))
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
        given(deliveryService.listDeliveries(SUB_ID, null, "DEAD", "wxid_a", 1L, 20L)).willReturn(page);
        given(deliveryService.listDeliveries(SUB_ID, null, null, null, 1L, 20L)).willReturn(page);
        given(deliveryService.listDeliveries(null, 7L, null, null, 1L, 20L)).willReturn(page);

        assertThat(handle(MessageType.DELIVERY_LIST,
                "{\"subscription_id\":\"5\",\"status\":\"DEAD\",\"account\":\"wxid_a\"}")).isSameAs(page);
        verify(deliveryService).listDeliveries(SUB_ID, null, "DEAD", "wxid_a", 1L, 20L);
        assertThat(handle(MessageType.DELIVERY_LIST, "{\"subscription_id\":\"5\"}"))
                .as("不带 status = 不过滤").isSameAs(page);
        assertThat(handle(MessageType.DELIVERY_LIST, "{\"consumer_id\":\"7\"}"))
                .as("v1.2.1：不带订阅 = 跨订阅按消费者过滤").isSameAs(page);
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

    @Test
    void skipAndSkipPendingAndStatsForwardToTheService() throws Exception {
        given(deliveryService.skipAsAdmin(33L)).willReturn(33L);
        assertThat(handle(MessageType.DELIVERY_SKIP, "{\"delivery_id\":\"33\"}"))
                .isEqualTo(Map.of("delivery_id", 33L));

        given(deliveryService.skipAllPendingAsAdmin(SUB_ID)).willReturn(4);
        assertThat(handle(MessageType.DELIVERY_SKIP_PENDING, "{\"subscription_id\":\"5\"}"))
                .as("清队返回跳过行数").isEqualTo(Map.of("skipped", 4));

        DeliveryStatsVO stats = new DeliveryStatsVO(
                new DeliveryStatsTotalsVO(1, 0, 2, 0, 0, null), List.of());
        given(deliveryService.stats(7L, null, "wxid_a")).willReturn(stats);
        assertThat(handle(MessageType.DELIVERY_STATS, "{\"consumer_id\":\"7\",\"account\":\"wxid_a\"}"))
                .isSameAs(stats);
        verify(deliveryService).stats(7L, null, "wxid_a");
    }
}
