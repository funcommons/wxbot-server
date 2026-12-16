package com.wechat.sync.server.msg.pull;

import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageStream;

import java.util.List;

/**
 * 一条拉取流（MESSAGE_API_DESIGN §9 服务端骨架的 {@code PullStream}）。
 *
 * <p>只有「取件」一个动作：挂起、唤醒、限流、鉴权都在 {@link MessagePullService} / {@link PullWaiter}。
 * 租约型流的 {@code fetch} 就是认领——调用即产生副作用，所以长轮询期间只在「有信号或兜底复核」时调用它，
 * 认领发生在返回那一刻。
 */
public interface PullStream {

    /** 本实现承接的流。 */
    MessageStream stream();

    default void onPoll(MessagePrincipal principal, PullRequest request) {
        // 大多数流没有额外观测；task 流在这里、且只在每个外部请求的入口记一次活性。
    }

    /**
     * 取件。
     *
     * @throws fun.commons.framework4j.web.ApiException 参数非法（10102）或主体无权（10300）等，码同现有接口
     */
    PullBatch fetch(MessagePrincipal principal, PullRequest request);

    /** 挂起等待时监听的信号键（按主体：任务流按账号、投递流按消费者、事件流全局）。 */
    List<String> signalKeys(MessagePrincipal principal, PullRequest request);
}
