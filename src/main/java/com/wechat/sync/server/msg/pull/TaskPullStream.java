package com.wechat.sync.server.msg.pull;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageEnvelope;
import com.wechat.sync.server.msg.MessageIds;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageStream;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.task.dto.TaskClaimVO;
import com.wechat.sync.server.task.service.TaskService;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code task} 流：client 认领任务。
 *
 * <p>取件即认领：复用 {@link TaskService#claim}（SKIP LOCKED、attempts +1、发 lease_id、
 * 同事务写 run 日志），每条认领结果包成一个 {@code task.dispatch} 下发。{@code payload}
 * 按 MESSAGE_API_DESIGN §4.4 归一化 7 从 JSON 字符串还原为 JSON 对象。
 */
@Component
@RequiredArgsConstructor
public class TaskPullStream implements PullStream {

    private final TaskService taskService;
    private final MessageCodec codec;

    @Override
    public MessageStream stream() {
        return MessageStream.TASK;
    }

    @Override
    public void onPoll(MessagePrincipal principal, PullRequest request) {
        String account = requireAccount(principal);
        principal.run(() -> taskService.observeTaskPoll(account, request.taskTypes()));
    }

    @Override
    public PullBatch fetch(MessagePrincipal principal, PullRequest request) {
        String account = requireAccount(principal);
        List<TaskClaimVO> claimed = principal.call(
                () -> taskService.claim(account, request.limit(), request.taskTypes()));
        if (claimed.isEmpty()) {
            return PullBatch.empty();
        }
        List<MessageEnvelope> messages = new ArrayList<>(claimed.size());
        for (TaskClaimVO task : claimed) {
            ObjectNode data = (ObjectNode) codec.toJson(task);
            codec.expandJsonStrings(data, MessageCodec.TASK_JSON_FIELDS);
            messages.add(dispatch(data));
        }
        // 认领到 limit 条时可能还有货：提示性，不为此多认领
        return new PullBatch(messages, null, claimed.size() >= request.limit());
    }

    @Override
    public List<String> signalKeys(MessagePrincipal principal, PullRequest request) {
        return List.of(PullWaiter.taskKey(principal.account()));
    }

    private String requireAccount(MessagePrincipal principal) {
        String account = principal.account();
        if (account == null || account.isBlank()) {
            throw new ApiException(ApiCode.FORBIDDEN, "令牌缺少 account claim，无法定位任务归属账号");
        }
        return account;
    }

    private MessageEnvelope dispatch(ObjectNode data) {
        return MessageEnvelope.dispatch(MessageIds.dispatch(), MessageType.TASK_DISPATCH, now(), null, null, data);
    }

    private static String now() {
        return String.valueOf(System.currentTimeMillis());
    }
}
