package com.wechat.sync.server.msg.pull;

import com.wechat.sync.server.msg.MessageData;
import com.wechat.sync.server.msg.MessageStream;

import java.util.List;

/**
 * 一次拉取请求（MESSAGE_API_DESIGN §6.2 请求体；HTTP 是 {@code POST /v1/pull} 的 body，
 * WebSocket 是 {@code pull} 帧的 {@code data}）。字段已校验并落到缺省值。
 *
 * @param stream 流
 * @param limit  本次最多返回条数（1..上限）
 * @param waitMs 没有可取消息时最多挂起的毫秒数；0 = 立即返回
 * @param cursor 仅 {@code event}：上次返回的 {@code next_cursor}；null = 从当前末尾开始
 * @param filter 流特定过滤（已确认是 JSON 对象；缺失时为空）
 */
public record PullRequest(MessageStream stream, int limit, int waitMs, String cursor, MessageData filter) {

    /** {@code task} 流过滤：任务类型白名单；null = 不过滤。 */
    public List<String> taskTypes() {
        return filter.stringList("task_types");
    }

    /** {@code delivery} 流过滤：订阅 id 白名单；null = 该消费者的全部 POLL 订阅。 */
    public List<Long> subscriptionIds() {
        return filter.longList("subscription_ids");
    }

    /** {@code event} 流过滤：事件类型白名单；null = 全部类型。 */
    public List<String> eventTypes() {
        return filter.stringList("types");
    }
}
