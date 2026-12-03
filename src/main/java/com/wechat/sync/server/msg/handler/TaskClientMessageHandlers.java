package com.wechat.sync.server.msg.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageData;
import com.wechat.sync.server.msg.MessageHandlerRegistry;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.task.dto.TaskClientRequests.CompleteRequest;
import com.wechat.sync.server.task.dto.TaskClientRequests.FailRequest;
import com.wechat.sync.server.task.dto.TaskClientRequests.RenewRequest;
import com.wechat.sync.server.task.service.TaskService;
import com.wechat.sync.server.task.support.TaskIdParser;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * client 的任务汇报：{@code task.report} / {@code task.renew}（MESSAGE_API_DESIGN §5.2 #7–#8，
 * TASK_DISPATCH §4 / §6）。认领在拉取接口的 {@code task} 流（{@code TaskPullStream}）。
 *
 * <p>主体归属：任务账号直接取 client 令牌的 {@code claims.account}（{@link MessagePrincipal#account()}），
 * 缺失视同越权（10300）；{@link TaskService} 内再做 {@code AccountBinding.checkBound}
 * （token ↔ 入参一致）+ {@code requireOwnedTask}（任务行归属比对）双层校验。
 *
 * <p>重放语义（§4.2 v1.1）：对「同 lease 的终态重放」返回 code=0（{@code replayed=true}，result / error 为
 * 既有值）——客户端网络重试不报错；租约失效一律 10603 由 service 抛出透传。
 *
 * <p>归一化（MESSAGE_API_DESIGN §4.4）：complete / fail 合并为 {@code task.report}（按 {@code outcome}
 * 分派到原来两个方法，入参仍用原 DTO 并走同一套校验）；原路径参数并入 {@code data}；
 * {@code result} 进来时是 JSON 对象，绑定时转回 DTO 要的 JSON 字符串。
 */
@Component
@RequiredArgsConstructor
public class TaskClientMessageHandlers implements MessageHandlerRegistry.Registrar {

    private final TaskService taskService;
    private final MessageCodec codec;

    @Override
    public void register(MessageHandlerRegistry.Binding binding) {
        binding.on(MessageType.TASK_REPORT, this::report);
        binding.on(MessageType.TASK_RENEW, (principal, data) -> {
            long taskId = id(data, "task_id");
            RenewRequest request = codec.validated(new RenewRequest(data.text("lease_id")));
            return taskService.renew(account(principal), taskId, request.leaseId());
        });
    }

    /**
     * {@code task.report}：{@code {task_id, lease_id, outcome: succeeded|failed, result?, error?, retryable?}}。
     * 分派到 complete / fail；缺 {@code lease_id} 等约束失败仍走原 DTO 的校验（码与文案不变）。
     * {@code retryable} 缺省 false——契约错误不进重试循环是保守缺省。
     */
    private Object report(MessagePrincipal principal, MessageData data) {
        long taskId = id(data, "task_id");
        String outcome = data.requiredText("outcome");
        String leaseId = data.text("lease_id");
        switch (outcome) {
            case "succeeded" -> {
                CompleteRequest request = codec.validated(new CompleteRequest(leaseId, resultText(data.get("result"))));
                return taskService.complete(account(principal), taskId, request.leaseId(), request.result());
            }
            case "failed" -> {
                FailRequest request = codec.validated(
                        new FailRequest(leaseId, data.text("error"), data.optionalBoolean("retryable")));
                return taskService.fail(account(principal), taskId, request.leaseId(), request.error(),
                        Boolean.TRUE.equals(request.retryable()));
            }
            default -> throw HandlerSupport.invalid("outcome", "outcome 只允许 succeeded | failed", outcome);
        }
    }

    /** {@code result} 线上是 JSON 对象（归一化 7）；兼容旧的 JSON 字符串形态；非对象 → 10102。 */
    private static String resultText(JsonNode result) {
        if (result == null || result.isNull()) {
            return null;
        }
        if (result.isTextual()) {
            return result.asText();
        }
        if (result.isObject()) {
            return result.toString();
        }
        throw HandlerSupport.invalid("result", "result 必须是 JSON 对象", result.toString());
    }

    /** client 令牌的任务归属账号（policy.client.key=[account]，正常签发必有；缺失视同越权）。 */
    private static String account(MessagePrincipal principal) {
        String account = principal.account();
        if (account == null || account.isBlank()) {
            throw new ApiException(ApiCode.FORBIDDEN, "令牌缺少 account claim，无法定位任务归属账号");
        }
        return account;
    }

    /** 原路径参数：缺失 → 10101；非数字 → 10102（{@link TaskIdParser} 的文案）。 */
    private static long id(MessageData data, String field) {
        return TaskIdParser.parse(data.requiredText(field), field);
    }
}
