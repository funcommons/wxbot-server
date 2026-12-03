package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.common.WxErrorCode;
import com.wechat.sync.server.msg.MessageHandler;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.subscription.entity.WxSubscriptionDeliveryEntity;
import com.wechat.sync.server.subscription.service.DeliveryService;
import com.wechat.sync.server.subscription.service.DeliveryVOs.AckItemResult;
import com.wechat.sync.server.subscription.service.DeliveryVOs.DeliveryAckCommand;
import fun.commons.framework4j.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * consumer 的投递确认 {@code delivery.report} 单测：订阅归属从投递行反查（行不存在 → 10605、不属于该消费者
 * → 10300），{@code outcome} 分派到 ack / nack 的单元素批次，回执 {@code {delivery_id, replayed}}
 * （原 10700 部分成功里的逐条失败，在这里成为这一条回执自己的失败码 10606）。
 */
@ExtendWith(MockitoExtension.class)
class DeliveryMessageHandlersTest extends HandlerTestSupport {

    private static final long CONSUMER_ID = 7L;
    private static final long SUB_ID = 5L;
    private static final long DELIVERY_ID = 101L;

    @Mock private DeliveryService deliveryService;

    private MessageHandler report;

    @BeforeEach
    void setUp() {
        report = registered(new DeliveryMessageHandlers(deliveryService)).get(MessageType.DELIVERY_REPORT);
    }

    private WxSubscriptionDeliveryEntity row(Long consumerId) {
        WxSubscriptionDeliveryEntity row = new WxSubscriptionDeliveryEntity();
        row.setId(DELIVERY_ID);
        row.setSubscriptionId(SUB_ID);
        row.setConsumerId(consumerId);
        row.setStatus("DISPATCHED");
        return row;
    }

    @Test
    void ackResolvesTheSubscriptionFromTheRowAndReturnsTheReplayFlag() throws Exception {
        given(deliveryService.getDelivery(DELIVERY_ID)).willReturn(row(CONSUMER_ID));
        given(deliveryService.ack(SUB_ID, CONSUMER_ID, List.of(new DeliveryAckCommand(DELIVERY_ID, "lease-a"))))
                .willReturn(List.of(new AckItemResult(DELIVERY_ID, true, false, null)));

        assertThat(report.handle(consumer(CONSUMER_ID), data("{\"delivery_id\":\"" + DELIVERY_ID
                + "\",\"lease_id\":\"lease-a\",\"outcome\":\"ack\"}")))
                .isEqualTo(Map.of("delivery_id", "101", "replayed", false));

        given(deliveryService.ack(SUB_ID, CONSUMER_ID, List.of(new DeliveryAckCommand(DELIVERY_ID, "lease-a"))))
                .willReturn(List.of(new AckItemResult(DELIVERY_ID, true, true, null)));
        assertThat(report.handle(consumer(CONSUMER_ID), data("{\"delivery_id\":\"" + DELIVERY_ID
                + "\",\"lease_id\":\"lease-a\",\"outcome\":\"ack\"}")))
                .as("同 lease 的终态重放：幂等成功").isEqualTo(Map.of("delivery_id", "101", "replayed", true));
    }

    @Test
    void nackGoesThroughTheSameOwnershipResolution() throws Exception {
        given(deliveryService.getDelivery(DELIVERY_ID)).willReturn(row(CONSUMER_ID));
        given(deliveryService.nack(SUB_ID, CONSUMER_ID, List.of(new DeliveryAckCommand(DELIVERY_ID, "lease-a"))))
                .willReturn(List.of(new AckItemResult(DELIVERY_ID, true, false, null)));

        assertThat(report.handle(consumer(CONSUMER_ID), data("{\"delivery_id\":\"" + DELIVERY_ID
                + "\",\"lease_id\":\"lease-a\",\"outcome\":\"nack\"}")))
                .isEqualTo(Map.of("delivery_id", "101", "replayed", false));
    }

    /** 行不属于该消费者 → 10300；请求里不再需要订阅 id，归属由服务端反查。 */
    @Test
    void someoneElsesDeliveryIsForbiddenBeforeAnyAck() {
        given(deliveryService.getDelivery(DELIVERY_ID)).willReturn(row(8L));
        given(deliveryService.getDelivery(999L)).willReturn(row(null));

        for (long deliveryId : new long[]{DELIVERY_ID, 999L}) {
            assertThatThrownBy(() -> report.handle(consumer(CONSUMER_ID),
                    data("{\"delivery_id\":\"" + deliveryId + "\",\"lease_id\":\"l\",\"outcome\":\"ack\"}")))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10300));
        }
        verify(deliveryService, org.mockito.Mockito.never()).ack(anyLong(), anyLong(), anyList());
        verify(deliveryService, org.mockito.Mockito.never()).nack(anyLong(), anyLong(), anyList());
    }

    @Test
    void aMissingDeliveryRowIsReportedAs10605WithoutTouchingTheStateMachine() {
        given(deliveryService.getDelivery(DELIVERY_ID)).willThrow(WxErrorCode.subscriptionNotFound("投递", DELIVERY_ID));

        assertThatThrownBy(() -> report.handle(consumer(CONSUMER_ID),
                data("{\"delivery_id\":\"" + DELIVERY_ID + "\",\"lease_id\":\"l\",\"outcome\":\"ack\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10605));
        verify(deliveryService, org.mockito.Mockito.never()).ack(anyLong(), anyLong(), anyList());
    }

    /** 租约失效 / 已易主：service 的逐条失败在这条回执上就是它自己的 10606。 */
    @Test
    void aLeaseLostInsideTheStateMachineBecomesThisReceiptsOwnFailure() {
        given(deliveryService.getDelivery(DELIVERY_ID)).willReturn(row(CONSUMER_ID));
        given(deliveryService.ack(SUB_ID, CONSUMER_ID, List.of(new DeliveryAckCommand(DELIVERY_ID, "stale"))))
                .willReturn(List.of(new AckItemResult(DELIVERY_ID, false, false, "租约已失效或已易主")));

        assertThatThrownBy(() -> report.handle(consumer(CONSUMER_ID),
                data("{\"delivery_id\":\"" + DELIVERY_ID + "\",\"lease_id\":\"stale\",\"outcome\":\"ack\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(10606);
                    assertThat(e.getMessage()).contains("租约已失效");
                });
    }

    @Test
    void missingPiecesAreRejectedBeforeTheRowIsLoaded() throws Exception {
        String[][] cases = {
                {"{}", "10101"},                                             // delivery_id 缺失
                {"{\"delivery_id\":\"101\"}", "10101"},                        // lease_id / outcome 缺失
                {"{\"delivery_id\":\"101\",\"lease_id\":\"l\"}", "10101"},     // outcome 缺失
                {"{\"delivery_id\":\"abc\",\"lease_id\":\"l\",\"outcome\":\"ack\"}", "10102"},
                {"{\"delivery_id\":\" \",\"lease_id\":\"l\",\"outcome\":\"ack\"}", "10101"},
        };
        for (String[] c : cases) {
            assertThatThrownBy(() -> report.handle(consumer(CONSUMER_ID), data(c[0])))
                    .as("data=%s", c[0])
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(Integer.parseInt(c[1])));
        }

        // consumer 主体的标识必须是数字：非数字即 10300（不落库）
        MessagePrincipal odd = new MessagePrincipal(MessagePrincipal.Kind.CONSUMER, "not-a-number", null, Map.of(), 0);
        assertThatThrownBy(() -> report.handle(odd, data("{\"delivery_id\":\"101\",\"lease_id\":\"l\",\"outcome\":\"ack\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10300));
        verifyNoInteractions(deliveryService);
    }

    /** outcome 闭集 ack | nack：行在、归属也对，其它值 → 10102，ack / nack 都不调。 */
    @Test
    void anUnknownOutcomeIsRejectedAfterOwnershipResolved() throws Exception {
        given(deliveryService.getDelivery(DELIVERY_ID)).willReturn(row(CONSUMER_ID));

        assertThatThrownBy(() -> report.handle(consumer(CONSUMER_ID),
                data("{\"delivery_id\":\"" + DELIVERY_ID + "\",\"lease_id\":\"l\",\"outcome\":\"maybe\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(10102);
                    assertThat(e.getMessage()).contains("outcome 只允许 ack | nack");
                });
        verify(deliveryService, org.mockito.Mockito.never()).ack(anyLong(), anyLong(), anyList());
        verify(deliveryService, org.mockito.Mockito.never()).nack(anyLong(), anyLong(), anyList());
    }
}
