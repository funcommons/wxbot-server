package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.account.service.TokenService;
import com.wechat.sync.server.msg.MessageHandler;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.msg.MessageValidationException;
import com.wechat.sync.server.task.dto.TaskClientRequests.CompleteRequest;
import com.wechat.sync.server.task.dto.TaskClientRequests.FailRequest;
import com.wechat.sync.server.task.dto.TaskClientRequests.RenewRequest;
import com.wechat.sync.server.task.dto.TaskReportResult;
import com.wechat.sync.server.task.service.TaskService;
import fun.commons.framework4j.web.ApiException;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.validation.FieldError;

import java.util.Arrays;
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
 * client 的任务汇报处理器单测（原 {@code TaskControllersTest} 的 client 段搬过来；认领已改在拉取接口的
 * {@code task} 流，不在这里）：任务归属账号取自 client 令牌的 {@code claims.account}（缺失视同越权 10300）、
 * 原 {@code complete} / {@code fail} / {@code renew} 三个端点的语义不变（同 lease 终态重放返回成功结果、
 * 租约失效 10603 透传、{@code retryable} 缺省 false、缺 {@code lease_id} 走原 DTO 校验）。
 */
@ExtendWith(MockitoExtension.class)
class TaskClientMessageHandlersTest extends HandlerTestSupport {

    private static final String ACCOUNT = "wxid_t9test_a";

    @Mock private TaskService taskService;

    private Map<MessageType, MessageHandler> handlers;

    @BeforeEach
    void setUp() {
        handlers = registered(new TaskClientMessageHandlers(taskService, codec));
    }

    // ------------------------------------------------------------ task.report（succeeded）

    @Test
    void reportSucceededForwardsTheLeaseAndTurnsTheObjectResultIntoJsonText() throws Exception {
        given(taskService.complete(ACCOUNT, 42L, "lease-1", "{\"n\":1}"))
                .willReturn(new TaskReportResult(false, "SUCCEEDED", "{\"n\":1}", null));

        Object result = handlers.get(MessageType.TASK_REPORT).handle(client(ACCOUNT), data(
                "{\"task_id\":\"42\",\"lease_id\":\"lease-1\",\"outcome\":\"succeeded\",\"result\":{\"n\":1}}"));

        assertThat(result).as("生效 / 重放的 code=0 由网关按「未抛异常」落，处理器只交回结果")
                .isEqualTo(new TaskReportResult(false, "SUCCEEDED", "{\"n\":1}", null));
    }

    @Test
    void reportSucceededStillAcceptsAResultWrittenAsAJsonString() throws Exception {
        given(taskService.complete(ACCOUNT, 43L, "lease-2", "{}"))
                .willReturn(new TaskReportResult(true, "SUCCEEDED", "{\"n\":0}", null));

        Object result = handlers.get(MessageType.TASK_REPORT).handle(client(ACCOUNT), data(
                "{\"task_id\":\"43\",\"lease_id\":\"lease-2\",\"outcome\":\"succeeded\",\"result\":\"{}\"}"));

        assertThat(result).as("同 lease 的终态重放不报错（§4.2），replayed=true")
                .isEqualTo(new TaskReportResult(true, "SUCCEEDED", "{\"n\":0}", null));
        given(taskService.complete(ACCOUNT, 44L, "lease-3", null))
                .willReturn(new TaskReportResult(false, "SUCCEEDED", null, null));
        handlers.get(MessageType.TASK_REPORT).handle(client(ACCOUNT), data(
                "{\"task_id\":\"44\",\"lease_id\":\"lease-3\",\"outcome\":\"succeeded\"}"));
        verify(taskService).complete(ACCOUNT, 44L, "lease-3", null);      // 不带 result 也是合法汇报
    }

    @Test
    void reportPropagatesLeaseLostWithoutRewritingIt() {
        given(taskService.complete(any(), anyLong(), any(), any()))
                .willThrow(new ApiException(10603, "租约已失效"));

        assertThatThrownBy(() -> handlers.get(MessageType.TASK_REPORT).handle(client(ACCOUNT), data(
                "{\"task_id\":\"9\",\"lease_id\":\"lease-x\",\"outcome\":\"succeeded\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10603));
    }

    // ------------------------------------------------------------ task.report（failed）

    @Test
    void reportFailedDefaultsRetryableToFalse() throws Exception {
        given(taskService.fail(ACCOUNT, 9L, "lease-1", "boom", false))
                .willReturn(new TaskReportResult(false, "PENDING", null, "boom"));

        Object result = handlers.get(MessageType.TASK_REPORT).handle(client(ACCOUNT),
                data("{\"task_id\":\"9\",\"lease_id\":\"lease-1\",\"outcome\":\"failed\",\"error\":\"boom\"}"));

        assertThat(result).as("retryable 缺省 false——契约错误不进重试循环").isEqualTo(new TaskReportResult(false, "PENDING", null, "boom"));

        handlers.get(MessageType.TASK_REPORT).handle(client(ACCOUNT), data(
                "{\"task_id\":\"9\",\"lease_id\":\"lease-1\",\"outcome\":\"failed\",\"error\":\"boom\",\"retryable\":true}"));
        verify(taskService).fail(ACCOUNT, 9L, "lease-1", "boom", true);
    }

    @Test
    void reportFailedForwardsAMissingErrorAsNull() throws Exception {
        given(taskService.fail(ACCOUNT, 9L, "lease-1", null, true))
                .willReturn(new TaskReportResult(false, "PENDING", null, null));
        handlers.get(MessageType.TASK_REPORT).handle(client(ACCOUNT),
                data("{\"task_id\":\"9\",\"lease_id\":\"lease-1\",\"outcome\":\"failed\",\"retryable\":true}"));
        verify(taskService).fail(ACCOUNT, 9L, "lease-1", null, true);
    }

    // ------------------------------------------------------------ task.renew

    @Test
    void renewForwardsTheTokenAccountAndTheLease() throws Exception {
        given(taskService.renew(ACCOUNT, 5L, "lease-9"))
                .willReturn(new TaskReportResult(false, "RUNNING", null, null));

        Object result = handlers.get(MessageType.TASK_RENEW).handle(client(ACCOUNT),
                data("{\"task_id\":\"5\",\"lease_id\":\"lease-9\"}"));

        assertThat(result).isEqualTo(new TaskReportResult(false, "RUNNING", null, null));
    }

    // ------------------------------------------------------------ 入参口径

    @Test
    void missingAccountClaimIsForbiddenBeforeTouchingTheService() {
        MessagePrincipal claimless = new MessagePrincipal(MessagePrincipal.Kind.CLIENT, "", TokenService.CLIENT_TYPE,
                Map.of(), 0);

        for (MessageType type : List.of(MessageType.TASK_REPORT, MessageType.TASK_RENEW)) {
            assertThatThrownBy(() -> handlers.get(type).handle(claimless, data(
                    "{\"task_id\":\"1\",\"lease_id\":\"l\",\"outcome\":\"succeeded\"}")))
                    .as("%s：令牌缺 account claim".formatted(type))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10300));
        }
        verifyNoInteractions(taskService);
    }

    @Test
    void pathIdsThatMovedIntoDataKeepTheMissing10101AndGarbage10102Codes() {
        for (MessageType type : List.of(MessageType.TASK_REPORT, MessageType.TASK_RENEW)) {
            assertThatThrownBy(() -> handlers.get(type).handle(client(ACCOUNT), data("{\"lease_id\":\"l\"}")))
                    .as("%s：task_id 缺失".formatted(type))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
            assertThatThrownBy(() -> handlers.get(type).handle(client(ACCOUNT), data(
                    "{\"task_id\":\"abc\",\"lease_id\":\"l\"}")))
                    .as("%s：task_id 非数字".formatted(type))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getCode()).isEqualTo(10102);
                        assertThat(e.getMessage()).isEqualTo("task_id 必须是数字: abc");
                    });
        }
        assertThatThrownBy(() -> handlers.get(MessageType.TASK_REPORT).handle(client(ACCOUNT), data(
                "{\"task_id\":\"1\",\"lease_id\":\"l\"}")))
                .as("outcome 缺失").isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
        assertThatThrownBy(() -> handlers.get(MessageType.TASK_REPORT).handle(client(ACCOUNT), data(
                "{\"task_id\":\"1\",\"lease_id\":\"l\",\"outcome\":\"maybe\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(10102);
                    assertThat(e.getMessage()).contains("outcome 只允许 succeeded | failed");
                });
        verifyNoInteractions(taskService);
    }

    @Test
    void reportRejectsAResultThatIsNeitherObjectNorString() {
        for (String result : new String[]{"5", "[1,2]", "true"}) {
            assertThatThrownBy(() -> handlers.get(MessageType.TASK_REPORT).handle(client(ACCOUNT), data(
                    "{\"task_id\":\"1\",\"lease_id\":\"l\",\"outcome\":\"succeeded\",\"result\":" + result + "}")))
                    .as("result=" + result)
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
        }
        verifyNoInteractions(taskService);
    }

    /** {@code lease_id} 是汇报凭据：缺失仍走原 DTO 的 {@code @NotBlank}（网关译成 10100 + error[]），service 零交互。 */
    @Test
    void reportAndRenewStillRequireTheLeaseId() {
        for (String body : new String[]{
                "{\"task_id\":\"1\",\"outcome\":\"succeeded\"}",
                "{\"task_id\":\"1\",\"outcome\":\"succeeded\",\"result\":{}}",
                "{\"task_id\":\"1\",\"outcome\":\"failed\",\"error\":\"x\",\"retryable\":true}"}) {
            assertThatThrownBy(() -> handlers.get(MessageType.TASK_REPORT).handle(client(ACCOUNT), data(body)))
                    .isInstanceOfSatisfying(MessageValidationException.class,
                            e -> assertThat(rejectedFields(e)).containsExactly("leaseId"));
        }
        assertThatThrownBy(() -> handlers.get(MessageType.TASK_RENEW).handle(client(ACCOUNT), data("{\"task_id\":\"1\"}")))
                .isInstanceOfSatisfying(MessageValidationException.class,
                        e -> assertThat(rejectedFields(e)).containsExactly("leaseId"));
        verifyNoInteractions(taskService);
    }

    /** lease_id 是汇报凭据（§4.2 以它为条件）：三个汇报 record 的该字段必须有 @NotBlank。 */
    @Test
    void reportRequestsDeclareNotBlankLeaseId() {
        for (Class<?> type : List.of(CompleteRequest.class, FailRequest.class, RenewRequest.class)) {
            // @NotBlank 的 target 不含 RECORD_COMPONENT：record 上它落在 backing field，须走字段反射
            assertThat(Arrays.stream(type.getDeclaredFields())
                    .filter(f -> f.getName().equals("leaseId")).findFirst().orElseThrow()
                    .getAnnotation(NotBlank.class))
                    .as(type.getSimpleName() + ".leaseId 必填注解").isNotNull();
        }
    }

    private static List<String> rejectedFields(MessageValidationException e) {
        return e.violation().getBindingResult().getFieldErrors().stream().map(FieldError::getField).toList();
    }
}
