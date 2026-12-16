package com.wechat.sync.server.msg.pull;

import com.fasterxml.jackson.databind.JsonNode;
import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageData;
import com.wechat.sync.server.msg.MessageGateway;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageProperties;
import com.wechat.sync.server.msg.MessageStream;
import com.wechat.sync.server.msg.MessageType;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * 拉取编排（MESSAGE_API_DESIGN §6.2）：请求规范化 → 主体鉴权 → 取件（必要时挂起）。
 * HTTP 的 {@code POST /v1/pull} 与 WebSocket 的 {@code pull} 帧共用，所以两种传输下
 * 下发消息完全一致；只有 {@code wait_ms} 上限随传输不同（HTTP 30 秒 / WebSocket 300 秒）。
 *
 * <p>处理规则（§6.2）：
 * <ol>
 *   <li>有可取消息时立即取满 {@code limit} 返回，不为凑批等待；</li>
 *   <li>没有时挂起，首条到达即返回，或 {@code wait_ms} 到期返回空数组；</li>
 *   <li>认领发生在返回那一刻——挂起期间不占租约，连接中断不会留下「已认领未送达」的行。</li>
 * </ol>
 */
@Service
public class MessagePullService {

    /** 事件流可过滤的事件类型（MESSAGE_API_DESIGN §5.5）。 */
    private static final List<String> EVENT_TYPES = List.of(
            MessageType.MESSAGE_CREATED, MessageType.TASK_CHANGED, MessageType.DELIVERY_CHANGED);

    private final Map<MessageStream, PullStream> streams = new EnumMap<>(MessageStream.class);
    private final MessageCodec codec;
    private final MessageProperties properties;
    private final PullWaiter waiter;
    private final EventPullStream eventStream;

    public MessagePullService(List<PullStream> streamBeans, MessageCodec codec, MessageProperties properties,
                              PullWaiter waiter, EventPullStream eventStream) {
        for (PullStream bean : streamBeans) {
            PullStream previous = streams.put(bean.stream(), bean);
            if (previous != null) {
                throw new IllegalStateException("流 " + bean.stream().code() + " 登记了多个实现");
            }
        }
        if (streams.size() != MessageStream.values().length) {
            throw new IllegalStateException("拉取流实现不全: " + streams.keySet());
        }
        this.codec = codec;
        this.properties = properties;
        this.waiter = waiter;
        this.eventStream = eventStream;
    }

    /**
     * 解析并校验拉取请求。
     *
     * @param body      请求体（HTTP body / WebSocket {@code pull} 帧的 {@code data}）
     * @param transport 传输通道（决定 {@code wait_ms} 上限）
     * @throws ApiException 10103 缺失、10101 缺 {@code stream}、10102 取值非法（码同 §6.2 错误码表）
     */
    public PullRequest normalize(JsonNode body, MessageGateway.Transport transport) {
        MessageData data = MessageData.of(body, codec);
        if (!data.isPresent() || !body.isObject()) {
            throw new ApiException(ApiCode.BODY_FORMAT_ERROR, "请求体格式错误或缺失");
        }
        String streamCode = data.requiredText("stream");
        MessageStream stream = MessageStream.of(streamCode)
                .orElseThrow(() -> new ApiException(ApiCode.PARAM_FORMAT_ERROR,
                        "stream 非法: " + streamCode + "（可选 task / delivery / event）"));
        int limit = data.intOr("limit", stream.defaultLimit());
        if (limit < 1 || limit > stream.maxLimit()) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR,
                    "limit 须在 1.." + stream.maxLimit() + " 之间: " + limit);
        }
        int maxWait = transport == MessageGateway.Transport.WEBSOCKET
                ? properties.getWsMaxWaitMs() : stream.maxWaitMs();
        int waitMs = data.intOr("wait_ms", stream.defaultWaitMs());
        if (waitMs < 0 || waitMs > maxWait) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR,
                    "wait_ms 须在 0.." + maxWait + " 之间: " + waitMs);
        }
        String cursor = data.text("cursor");
        if (cursor != null && stream != MessageStream.EVENT) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, "cursor 仅 event 流支持");
        }
        if (cursor != null && cursor.isBlank()) {
            cursor = null;
        }
        MessageData filter = MessageData.of(data.get("filter"), codec);
        validateFilterShape(stream, filter);
        return new PullRequest(stream, limit, waitMs, cursor, filter);
    }

    /** 流特定过滤的字段形态预检（元素内容的业务校验在各流的取件里，码同现有接口）。 */
    private void validateFilterShape(MessageStream stream, MessageData filter) {
        if (filter.isPresent() && !filter.node().isObject()) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, "filter 必须是 JSON 对象");
        }
        switch (stream) {
            case TASK -> filter.stringList("task_types");
            case DELIVERY -> filter.longList("subscription_ids");
            case EVENT -> {
                List<String> types = filter.stringList("types");
                if (types != null) {
                    // 事件流没有「取件时的业务校验」这一步，未知类型在这里就报：否则是一个永远匹配不到的过滤
                    for (String type : types) {
                        if (!EVENT_TYPES.contains(type)) {
                            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR,
                                    "filter.types 含未知事件类型: " + type + "（可选 " + String.join(" / ", EVENT_TYPES) + "）");
                        }
                    }
                }
            }
        }
    }

    /** 主体是否有权使用该流（client 拉 {@code delivery}、consumer 拉 {@code task} 等 → 10300）。 */
    public void authorize(MessagePrincipal principal, PullRequest request) {
        if (!request.stream().allows(principal)) {
            throw new ApiException(ApiCode.FORBIDDEN,
                    "主体 " + principal.label() + " 无权拉取流 " + request.stream().code());
        }
    }

    /**
     * 取件。同步部分先取一次：有货立即返回（已完成的 future）；无货且 {@code wait_ms > 0}
     * 返回尚未完成的 future，由信号或超时完成。调用方按自己的传输方式决定怎么等这个 future
     * （HTTP 用 {@code DeferredResult}，WebSocket 直接回调）。
     *
     * @throws ApiException 首次取件的参数 / 权限 / 状态错误（复取阶段的错误经 future 异常传递）
     */
    public CompletableFuture<PullBatch> fetch(MessagePrincipal principal, PullRequest request) {
        PullStream stream = streams.get(request.stream());
        PullRequest effective = request;
        if (request.stream() == MessageStream.EVENT && request.cursor() == null) {
            // 首次不带游标：起点固定在当前末尾，长轮询期间的复取都从这个起点往后读
            effective = new PullRequest(request.stream(), request.limit(), request.waitMs(),
                    eventStream.tailCursor(), request.filter());
        }
        // 活性只在外部请求入口记一次；长轮询内 500ms 的兜底复取不能放大成持续账号 UPDATE。
        stream.onPoll(principal, effective);
        PullBatch first = stream.fetch(principal, effective);
        // 空批的游标一律取「实际使用的」游标：event 流不带游标时它就是本次固定的末尾游标——
        // 客户端拿着它续读才不会漏掉两次拉取之间到达的事件
        if (!first.isEmpty() || request.waitMs() <= 0) {
            return CompletableFuture.completedFuture(first.isEmpty() ? PullBatch.emptyAt(effective.cursor()) : first);
        }
        int capacity = properties.getMaxPendingPulls();
        if (capacity > 0 && waiter.waiting() >= capacity) {
            // 等待队列已满：不排队（否则每个长轮询都占着一条连接和一个等待位，越积越多），
            // 按限流同口径回绝——HTTP 429 + Retry-After / WebSocket 回执 10500
            throw new ApiException(ApiCode.TOO_MANY_REQUESTS,
                    "挂起的拉取已达上限 " + capacity + "，请稍后重试");
        }
        final PullRequest waiting = effective;
        PullBatch idle = PullBatch.emptyAt(effective.cursor());
        return waiter.await(() -> {
            PullBatch again = stream.fetch(principal, waiting);
            return again.isEmpty() ? Optional.empty() : Optional.of(again);
        }, stream.signalKeys(principal, waiting), request.waitMs(), idle);
    }

    /** 挂起拉取的并发上限（{@code wx-sync.msg.max-pending-pulls}；≤ 0 不限制）。 */
    public int pullCapacity() {
        return properties.getMaxPendingPulls();
    }

    /** 当前挂起（长轮询等待中）的拉取数。 */
    public int pendingPulls() {
        return waiter.waiting();
    }

    /**
     * 取件结果的响应 {@code data}（HTTP 与 WebSocket 同形）：
     * {@code {stream, has_more, next_cursor, server_time, messages[]}}。
     */
    public static Map<String, Object> responseData(String stream, PullBatch batch) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("stream", stream);
        data.put("has_more", batch.hasMore());
        data.put("next_cursor", batch.nextCursor());
        data.put("server_time", OffsetDateTime.now().toString());
        data.put("messages", batch.messages());
        return data;
    }
}
