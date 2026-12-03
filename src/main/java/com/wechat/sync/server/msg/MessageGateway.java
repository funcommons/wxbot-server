package com.wechat.sync.server.msg;

import com.fasterxml.jackson.databind.JsonNode;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiError;
import fun.commons.framework4j.web.ApiException;
import fun.commons.framework4j.web.ApiResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 推送网关：鉴权分派、逐条执行、幂等、限流、回执组装（MESSAGE_API_DESIGN §6.1 / §7.2 / §7.3）。
 *
 * <p>HTTP 的 {@code POST /v1/push}（一次一批）与 WebSocket 的请求帧（一次一条）走同一个
 * {@link #push}，所以两种传输下的回执在 {@code type / code / message / error / data} 上完全一致。
 *
 * <p>处理次序（批级 → 条级）：
 * <ol>
 *   <li>批级：条数 1–100、信封版本、匿名批次只许含 {@code auth.register}。不通过 → 整批未处理
 *       （抛 {@link ApiException}，{@code data} 为 null）。</li>
 *   <li>条级，逐条独立、批内顺序执行：信封字段 → 类型存在 → 主体有权 → 限流 → {@code mid} 幂等 →
 *       执行 → 归一化回执。任何一步失败只影响这一条，恰好一条回执。</li>
 * </ol>
 */
@Slf4j
@Service
public class MessageGateway {

    /** 传输通道：决定限流维度与文档口径（回执内容不因它而变）。 */
    public enum Transport { HTTP, WEBSOCKET }

    /**
     * 一次推送的调用上下文。
     *
     * @param transport 传输通道
     * @param traceId   本次调用（HTTP 一次请求 / WebSocket 一帧）的链路追踪 ID
     * @param dimension 限流维度（HTTP：{@code ip:<addr>}；WebSocket：主体 scope）；null = 不限流（白名单 IP）
     * @param anonymousScope 匿名主体的幂等隔离域（{@code anonymous:<ip>}），与限流是否豁免无关
     */
    public record Context(Transport transport, String traceId, String dimension, String anonymousScope) {
    }

    /**
     * 推送结果。
     *
     * @param replies           与请求等长同序的回执
     * @param retryAfterSeconds 被限流条目的最小建议等待秒数；没有被限流时为 null
     */
    public record PushResult(List<MessageEnvelope> replies, Integer retryAfterSeconds) {
    }

    /**
     * 回执的 {@code error[]}：空 / null 省略；多条时按（字段名, 子码）排序——校验器返回的违例集合是无序的，
     * 排序后回执可复现（同一入参每次都是同一个顺序），客户端与测试都不必关心顺序。
     */
    static List<ApiError> errors(ApiResponse<?> response) {
        List<ApiError> error = response.getError();
        if (error == null || error.isEmpty()) {
            return null;
        }
        if (error.size() == 1) {
            return error;
        }
        return error.stream().sorted(Comparator
                .comparing(ApiError::field, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ApiError::code, Comparator.nullsLast(Comparator.naturalOrder()))).toList();
    }

    /** 载荷里带 JSON 字符串字段的类型（任务 / 计划 / 执行历史 / 汇报）。 */
    private static final Set<MessageType> EXPAND_JSON_STRINGS = EnumSet.of(
            MessageType.TASK_LIST, MessageType.TASK_RUN_LIST, MessageType.SCHEDULE_LIST,
            MessageType.SCHEDULE_GET, MessageType.TASK_REPORT);

    private static final Pattern MID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");
    private static final Pattern TS_PATTERN = Pattern.compile("^[0-9]{13}$");

    /** 同 mid 的请求正在执行时，后来者最多等待的毫秒数。 */
    private static final long IN_FLIGHT_WAIT_MS = 3000L;
    private static final long IN_FLIGHT_POLL_MS = 20L;

    private final MessageHandlerRegistry registry;
    private final MessageCodec codec;
    private final MessageIdempotencyStore idempotency;
    private final MessageRateLimiter rateLimiter;
    private final MessageErrors messageErrors;
    private final MessageProperties properties;

    /** 运行指标（§7.6）。可选依赖：手工构造对象（单元测试）时是空操作。 */
    private MessageMetrics metrics = MessageMetrics.NOOP;

    public MessageGateway(MessageHandlerRegistry registry, MessageCodec codec,
                          MessageIdempotencyStore idempotency, MessageRateLimiter rateLimiter,
                          MessageErrors messageErrors, MessageProperties properties) {
        this.registry = registry;
        this.codec = codec;
        this.idempotency = idempotency;
        this.rateLimiter = rateLimiter;
        this.messageErrors = messageErrors;
        this.properties = properties;
    }

    @Autowired(required = false)
    void setMetrics(MessageMetrics metrics) {
        this.metrics = metrics == null ? MessageMetrics.NOOP : metrics;
    }

    /**
     * 推送一批请求消息。
     *
     * @param principal 已解析的主体（匿名批次的幂等隔离域取 {@code ctx.anonymousScope}）
     * @param ctx       调用上下文
     * @param messages  请求消息的 JSON 节点（每个是一个信封）
     * @return 与请求等长同序的回执
     * @throws ApiException 批级拒绝（10101 / 10102 / 10200），此时一条都没处理
     */
    public PushResult push(MessagePrincipal principal, Context ctx, List<JsonNode> messages) {
        int max = properties.getMaxPushMessages();
        if (messages == null || messages.isEmpty()) {
            throw new ApiException(ApiCode.PARAM_MISSING, "messages 必填且至少 1 条");
        }
        if (messages.size() > max) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, "messages 超过单次上限 " + max + " 条: " + messages.size());
        }
        boolean anonymous = MessageAuthenticator.isAnonymous(principal);
        for (JsonNode raw : messages) {
            JsonNode version = raw == null ? null : raw.get("v");
            if (version != null && !version.isNull()
                    && !(version.isIntegralNumber() && version.intValue() == MessageEnvelope.VERSION)) {
                throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, "不支持的信封版本（当前仅支持 v=1）");
            }
            if (anonymous && !MessageType.AUTH_REGISTER.code().equals(text(raw, "type"))) {
                // 未带令牌：不向匿名调用方泄露类型目录，统一按未登录处理
                throw new ApiException(ApiCode.UNAUTHORIZED, "未提供认证令牌");
            }
        }

        String scope = anonymous ? ctx.anonymousScope() : principal.scope();
        List<MessageEnvelope> replies = new ArrayList<>(messages.size());
        Integer minRetry = null;
        for (JsonNode raw : messages) {
            long started = System.nanoTime();
            Outcome outcome = handle(raw, principal, scope, ctx);
            replies.add(outcome.reply);
            metrics.push(ctx.transport(), text(raw, "type"), outcome.reply.code(), outcome.event,
                    System.nanoTime() - started);
            if (outcome.retryAfterSeconds != null
                    && (minRetry == null || outcome.retryAfterSeconds < minRetry)) {
                minRetry = outcome.retryAfterSeconds;
            }
        }
        return new PushResult(replies, minRetry);
    }

    /** 推送一条（WebSocket 请求帧的入口）。 */
    public PushResult pushOne(MessagePrincipal principal, Context ctx, JsonNode message) {
        return push(principal, ctx, List.of(message));
    }

    // ================================================================== 条级

    /**
     * 一条消息的处理结果。
     *
     * @param event 该条同时触发的事件（{@link MessageMetrics#EVENT_FORBIDDEN} /
     *              {@link MessageMetrics#EVENT_RATE_LIMITED} /
     *              {@link MessageMetrics#EVENT_IDEMPOTENT_REPLAY}）；正常执行为 null
     */
    private record Outcome(MessageEnvelope reply, Integer retryAfterSeconds, String event) {
        Outcome(MessageEnvelope reply, Integer retryAfterSeconds) {
            this(reply, retryAfterSeconds, null);
        }
    }

    private Outcome handle(JsonNode raw, MessagePrincipal principal, String scope, Context ctx) {
        if (raw == null || !raw.isObject()) {
            return new Outcome(replyTo(text(raw, "mid"), text(raw, "type"), ctx, ApiCode.BODY_FORMAT_ERROR.getCode(),
                    "信封必须是 JSON 对象", null,
                    List.of(ApiError.of("messages", "FORMAT_INVALID", "信封必须是 JSON 对象",
                            raw == null || raw.isNull() ? null : raw.toString()))), null);
        }
        String mid = text(raw, "mid");
        String type = text(raw, "type");
        String ts = text(raw, "ts");
        JsonNode data = raw.get("data");

        // 信封字段（§4.1）
        if (mid == null || mid.isBlank()) {
            return new Outcome(fail(mid, type, ctx, ApiCode.PARAM_MISSING, "mid", "PARAM_MISSING", "mid 必填", null), null);
        }
        if (!MID_PATTERN.matcher(mid).matches()) {
            return new Outcome(fail(mid, type, ctx, ApiCode.PARAM_FORMAT_ERROR, "mid", "FORMAT_INVALID",
                    "mid 须为 8–64 字符的 [A-Za-z0-9_-]", mid), null);
        }
        if (type == null || type.isBlank()) {
            return new Outcome(fail(mid, type, ctx, ApiCode.PARAM_MISSING, "type", "PARAM_MISSING", "type 必填", null), null);
        }
        if (ts == null || ts.isBlank()) {
            return new Outcome(fail(mid, type, ctx, ApiCode.PARAM_MISSING, "ts", "PARAM_MISSING", "ts 必填", null), null);
        }
        if (!TS_PATTERN.matcher(ts).matches()) {
            return new Outcome(fail(mid, type, ctx, ApiCode.PARAM_FORMAT_ERROR, "ts", "FORMAT_INVALID",
                    "ts 须为 13 位 epoch 毫秒字符串", ts), null);
        }
        if (data != null && !data.isNull() && !data.isObject()) {
            return new Outcome(fail(mid, type, ctx, ApiCode.PARAM_FORMAT_ERROR, "data", "FORMAT_INVALID",
                    "data 必须是 JSON 对象", null), null);
        }
        MessageEnvelope request = MessageEnvelope.request(mid, type, ts, data);

        // 类型存在（条级 10102，子码 UNKNOWN_TYPE）
        Optional<MessageType> found = MessageType.of(type);
        if (found.isEmpty()) {
            // 失败回执 data 一律 null（§4.4：唯一例外是处理器自己给出的 10700 部分成功）
            return new Outcome(replyTo(mid, type, ctx, ApiCode.PARAM_FORMAT_ERROR.getCode(), "未知的消息类型: " + type,
                    null, List.of(ApiError.of("type", "UNKNOWN_TYPE", "未知的消息类型", type))), null);
        }
        MessageType messageType = found.get();

        // 主体有权发该类型（条级 10300，不影响批内其它消息）
        if (!messageType.allows(principal)) {
            return new Outcome(replyTo(mid, type, ctx, ApiCode.FORBIDDEN.getCode(),
                    "主体 " + principal.label() + " 无权发送类型 " + type, null,
                    List.of(ApiError.of("type", "FORBIDDEN", "主体无权发送该类型", type))), null,
                    MessageMetrics.EVENT_FORBIDDEN);
        }

        // 限流：逐条裁决（条级 10500，子码 RATE_LIMITED）
        if (ctx.dimension() != null) {
            MessageRateLimiter.Verdict verdict = rateLimiter.acquire(ctx.dimension(), "push:" + type,
                    messageType.quotaPerMinute());
            if (!verdict.allowed()) {
                int retryAfter = Math.max(1, verdict.retryAfterSeconds());
                String message = "请求过于频繁，请 " + retryAfter + " 秒后重试";
                return new Outcome(replyTo(mid, type, ctx, ApiCode.TOO_MANY_REQUESTS.getCode(), message, null,
                        List.of(ApiError.of("type", "RATE_LIMITED", message, type))), retryAfter,
                    MessageMetrics.EVENT_RATE_LIMITED);
            }
        }

        // mid 幂等（§7.2 按类型分策略）
        if (messageType.idempotency() == MessageType.Idempotency.STORE) {
            return idempotent(request, messageType, principal, scope, ctx);
        }
        return new Outcome(execute(request, messageType, principal, ctx), null);
    }

    /**
     * 存回执类型的幂等执行：抢到 mid → 执行并存回执；没抢到 → 等在途请求完成后回放
     * （载荷一致）或回 10501（载荷不一致 / 仍在处理）。
     */
    private Outcome idempotent(MessageEnvelope request, MessageType type, MessagePrincipal principal,
                                String scope, Context ctx) {
        String key = idempotency.key(scope, request.mid());
        String hash = codec.hash((JsonNode) request.data());
        long deadline = System.currentTimeMillis() + IN_FLIGHT_WAIT_MS;
        while (true) {
            if (idempotency.acquire(key)) {
                MessageEnvelope reply = execute(request, type, principal, ctx);
                if (reply.code() != null && reply.code() == ApiCode.SYSTEM_BUSY.getCode()) {
                    idempotency.release(key);      // 系统错误不是确定性结果：不留占位，允许同 mid 重试
                } else {
                    idempotency.save(key, hash, reply);
                }
                return new Outcome(reply, null);
            }
            MessageIdempotencyStore.Lookup lookup = idempotency.get(key);
            if (lookup.found()) {
                if (Objects.equals(hash, lookup.hash())) {
                    // 回放首次回执的业务字段；mid / ts / trace_id 属于本次响应，重新生成
                    return new Outcome(MessageEnvelope.reply(request, MessageIds.reply(), now(), ctx.traceId(),
                            lookup.reply().code(), lookup.reply().message(), lookup.reply().error(),
                            lookup.reply().data()), null, MessageMetrics.EVENT_IDEMPOTENT_REPLAY);
                }
                return new Outcome(fail(request.mid(), request.type(), ctx, ApiCode.DUPLICATE_SUBMIT, "mid",
                        "DUPLICATE_SUBMIT", "同一 mid 的载荷与首次请求不一致", request.mid()), null);
            }
            if (System.currentTimeMillis() >= deadline) {
                return new Outcome(duplicateInFlight(request, ctx), null);
            }
            try {
                Thread.sleep(IN_FLIGHT_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Outcome(duplicateInFlight(request, ctx), null);
            }
        }
    }

    /** 同一 mid 的请求还在处理中（没抢到也没等到首次回执）。 */
    private MessageEnvelope duplicateInFlight(MessageEnvelope request, Context ctx) {
        return fail(request.mid(), request.type(), ctx, ApiCode.DUPLICATE_SUBMIT, "mid", "DUPLICATE_SUBMIT",
                "同一 mid 的请求正在处理中，请稍后重试", request.mid());
    }

    /** 执行一条消息并把结果（含各类异常）翻译成回执。 */
    private MessageEnvelope execute(MessageEnvelope request, MessageType type, MessagePrincipal principal,
                                    Context ctx) {
        long started = System.nanoTime();
        MessageHandler handler = registry.get(type);
        ApiResponse<?> response = principal.call(() -> invoke(handler, principal, (JsonNode) request.data(), type));
        if (log.isDebugEnabled()) {
            log.debug("[Msg] type={} subject={} code={} cost={}us", type.code(), principal.label(),
                    response.getCode(), (System.nanoTime() - started) / 1000);
        }
        boolean ok = response.getCode() == ApiCode.SUCCESS.getCode();
        // 失败回执 data 为 null；唯一例外是处理器自己给出的 10700 部分成功（data 与 error 并存）
        boolean withData = ok || response.getData() != null;
        return MessageEnvelope.reply(request, MessageIds.reply(), now(), ctx.traceId(),
                response.getCode(), response.getMessage(),
                errors(response),
                withData ? normalize(response.getData(), type) : null);
    }

    /** 调处理器；异常交给 {@link MessageErrors}（与 HTTP 响应同码同 error[]）。 */
    private ApiResponse<?> invoke(MessageHandler handler, MessagePrincipal principal, JsonNode data,
                                  MessageType type) {
        try {
            Object result = handler.handle(principal, new MessageData(data, codec));
            return result instanceof ApiResponse<?> response
                    ? response : ApiResponse.success(normalize(result, type));
        } catch (Exception | Error e) {
            return messageErrors.translate(e);
        }
    }

    // ================================================================== 回执归一化

    /**
     * 处理器结果 → 回执 {@code data}（§4.4 归一化 2 / 3 / 7）：
     * 无返回值 → {@code {}}；裸标量 → {@code {"value": ...}}；
     * 任务域的 {@code payload} / {@code result} 从 JSON 字符串还原为 JSON 对象。
     */
    JsonNode normalize(Object result, MessageType type) {
        JsonNode node = result == null ? null : codec.toJson(result);
        if (node == null || node.isNull()) {
            return codec.object();
        }
        if (node.isValueNode()) {
            return codec.object().set("value", node);
        }
        if (type != null && EXPAND_JSON_STRINGS.contains(type)) {
            codec.expandJsonStrings(node, MessageCodec.TASK_JSON_FIELDS);
        }
        return node;
    }

    // ================================================================== 回执组装

    private MessageEnvelope fail(String mid, String type, Context ctx, ApiCode code, String field,
                               String subCode, String message, Object rejected) {
        return replyTo(mid, type, ctx, code.getCode(), message, null,
                List.of(ApiError.of(field, subCode, message, rejected)));
    }

    /**
     * 构造一条回执（拿不到完整信封时也可用；{@code mid} / {@code type} 可为 null）。
     * 通道级的回执（{@code pull} / {@code session.open} / 解析失败）也走这里。
     */
    public MessageEnvelope replyTo(String mid, String type, Context ctx, int code, String message, Object data,
                                   List<ApiError> error) {
        MessageEnvelope target = MessageEnvelope.request(mid, type, null, data);
        return MessageEnvelope.reply(target, MessageIds.reply(), now(), ctx.traceId(), code, message, error, data);
    }

    /** 业务信封 → 回执（拉取 / 会话层的错误路径）：失败时 {@code data} 为 null，成功无数据为 {@code {}}。 */
    public MessageEnvelope replyOf(MessageEnvelope request, Context ctx, ApiResponse<?> response) {
        boolean ok = response.getCode() == ApiCode.SUCCESS.getCode();
        boolean withData = ok || response.getData() != null;
        return MessageEnvelope.reply(request, MessageIds.reply(), now(), ctx.traceId(),
                response.getCode(), response.getMessage(),
                errors(response),
                withData ? normalize(response.getData(), null) : null);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static String now() {
        return String.valueOf(System.currentTimeMillis());
    }

    /**
     * 批级 10700 的 {@code error[]}：每条失败回执一项（{@code field} 指向请求下标，{@code rejected_value}
     * 是它的 {@code mid}）。回执数组本身是权威明细，这里只是让只看外层的客户端也能定位失败项。
     */
    public static List<ApiError> summaryErrors(List<MessageEnvelope> replies) {
        List<ApiError> out = new ArrayList<>();
        for (int i = 0; i < replies.size(); i++) {
            MessageEnvelope reply = replies.get(i);
            if (reply.isOk()) {
                continue;
            }
            boolean detailed = reply.error() != null && !reply.error().isEmpty();
            String subCode = detailed ? reply.error().get(0).code() : String.valueOf(reply.code());
            String message = detailed ? reply.message() + "（" + reply.error().get(0).message() + "）" : reply.message();
            out.add(ApiError.of("messages[" + i + "]", subCode, message, reply.replyTo()));
        }
        return out;
    }
}
