package com.wechat.sync.server.msg;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.ratelimit.config.RateLimitProperties;
import fun.commons.framework4j.web.ApiException;
import fun.commons.framework4j.web.ApiResponse;
import fun.commons.framework4j.web.TraceContext;
import com.wechat.sync.server.msg.pull.MessagePullService;
import com.wechat.sync.server.msg.pull.PullBatch;
import com.wechat.sync.server.msg.pull.PullRequest;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 消息化接口的两个 HTTP 入口（MESSAGE_API_DESIGN §5.1）：
 * <ul>
 *   <li>{@code POST /v1/push}（API-MSG-001）：请求消息一批进、回执等长同序出；</li>
 *   <li>{@code POST /v1/pull}（API-MSG-002）：按流取件；{@code wait_ms > 0} 且暂无消息时挂起
 *       （异步 Servlet，不占容器线程）。</li>
 * </ul>
 * 两个方法都不带 {@code @RequiresToken}（{@code auth.register} 允许匿名），令牌由
 * {@link MessageAuthenticator} 解析；鉴权、幂等、限流、执行全在 {@link MessageGateway} /
 * {@link MessagePullService}，与 WebSocket 共用同一套。
 *
 * <p>HTTP 状态：业务结果一律 200（含整批拒绝与条级失败，code 在信封里）；只有拉取被限流是
 * 429 + 信封 10500（同现状）。外层 {@code ApiResponse} 只是批容器，回执 / 下发的权威形态在信封里。
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class MessageController {

    public static final String PUSH_PATH = "/v1/push";
    public static final String PULL_PATH = "/v1/pull";

    /** 长轮询的 Servlet 超时余量：等待器自己在 {@code wait_ms} 到点返回，这里只是兜底。 */
    static final long PULL_GRACE_MS = 5_000L;

    /** 拉取请求体上限（几个标量字段，1 MiB 绰绰有余）。 */
    private static final long MAX_PULL_BODY_BYTES = 1L << 20;

    private final MessageGateway gateway;
    private final MessageAuthenticator authenticator;
    private final MessageCodec codec;
    private final MessageErrors messageErrors;
    private final MessagePullService pullService;
    private final MessageRateLimiter rateLimiter;
    private final MessageProperties properties;
    private final ObjectProvider<RateLimitProperties> rateLimitProperties;
    private final MessageMetrics metrics;

    // ================================================================== 推送

    /** API-MSG-001：推送一批请求消息，返回等长同序的回执。 */
    @PostMapping(path = PUSH_PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<?>> push(HttpServletRequest request) throws IOException {
        String traceId = traceId();
        try {
            JsonNode root = parse(readBody(request, properties.getMaxPushBodyBytes(), "推送请求体"));
            List<JsonNode> messages = messages(root);
            MessagePrincipal principal =
                    authenticator.fromAuthorizationHeader(request.getHeader(HttpHeaders.AUTHORIZATION));
            String ip = MessageHttp.clientIp(request);
            MessageGateway.Context ctx = new MessageGateway.Context(MessageGateway.Transport.HTTP, traceId,
                    rateLimiter.isWhitelisted(ip) ? null : "ip:" + ip, "anonymous:" + ip);
            MessageGateway.PushResult result = gateway.push(principal, ctx, messages);
            return pushResponse(result, traceId);
        } catch (RuntimeException e) {
            // 整批未处理（批级校验 / 令牌无效 / 请求体不可读）：与现有接口同码的信封，HTTP 200
            ApiResponse<?> rejected = messageErrors.translate(e);
            metrics.pushBatchRejected(MessageGateway.Transport.HTTP, rejected.getCode());
            if (log.isDebugEnabled()) {
                log.debug("[Msg] push transport=http 整批未处理 code={} message={}", rejected.getCode(),
                        rejected.getMessage());
            }
            return ResponseEntity.ok().body(rejected);
        }
    }

    /** 批容器：全部成功 → 0；至少一条失败（含全部失败）→ 10700 + 每条失败一项的 {@code error[]}。 */
    private ResponseEntity<ApiResponse<?>> pushResponse(MessageGateway.PushResult result, String traceId) {
        List<MessageEnvelope> replies = result.replies();
        if (log.isDebugEnabled()) {
            List<String> lines = new ArrayList<>(replies.size());
            for (int i = 0; i < replies.size(); i++) {
                MessageEnvelope reply = replies.get(i);
                lines.add(reply.type() + "=" + reply.code());
            }
            log.debug("[Msg] push transport=http n={} {}", replies.size(), String.join(" ", lines));
        }
        Map<String, Object> data = Map.of("replies", replies);
        boolean allOk = replies.stream().allMatch(MessageEnvelope::isOk);
        ApiResponse<Map<String, Object>> envelope = allOk
                ? ApiResponse.success(data)
                : ApiResponse.partialSuccess(data, MessageGateway.summaryErrors(replies));
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok();
        if (result.retryAfterSeconds() != null) {
            // 逐条裁决：被限流的条目在回执里是 10500，HTTP 仍 200；头里给最小等待秒数
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(result.retryAfterSeconds()));
        }
        return builder.body(envelope.withTraceId(traceId));
    }

    /** 请求体 → 信封数组；缺 {@code messages} 交给网关报 10101。 */
    private static List<JsonNode> messages(JsonNode root) {
        JsonNode messages = root.get("messages");
        if (messages == null || messages.isNull()) {
            return List.of();
        }
        if (!messages.isArray()) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, "messages 必须是数组");
        }
        List<JsonNode> out = new ArrayList<>(messages.size());
        messages.forEach(out::add);
        return out;
    }

    private JsonNode parse(byte[] body) {
        if (body.length == 0) {
            throw new HttpMessageNotReadableException("请求体为空", new IllegalArgumentException("empty body"));
        }
        JsonNode root;
        try {
            root = codec.parse(new String(body, StandardCharsets.UTF_8));
        } catch (JsonProcessingException e) {
            throw new HttpMessageNotReadableException("请求体不是合法 JSON", e);
        }
        if (!root.isObject()) {
            throw new HttpMessageNotReadableException("请求体必须是 JSON 对象",
                    new IllegalArgumentException("not an object"));
        }
        return root;
    }

    /**
     * 读取请求体并限长（gzip 请求由 {@code GzipRequestDecompressFilter} 先行解压，这里量的是解压后字节）；
     * 超过上限 → 10505（批级，整批未处理）。
     */
    private static byte[] readBody(HttpServletRequest request, long maxBytes, String what) throws IOException {
        long declared = request.getContentLengthLong();
        if (declared > maxBytes) {
            throw oversize(what, maxBytes);
        }
        int cap = (int) Math.min(maxBytes + 1, Integer.MAX_VALUE);
        byte[] bytes;
        try (InputStream in = request.getInputStream()) {
            bytes = in.readNBytes(cap);
        }
        if (bytes.length > maxBytes) {
            throw oversize(what, maxBytes);
        }
        return bytes;
    }

    private static ApiException oversize(String what, long maxBytes) {
        return new ApiException(ApiCode.FILE_SIZE_EXCEED, what + "超过大小上限 " + maxBytes + " 字节");
    }

    // ================================================================== 拉取

    /** API-MSG-002：按流取件。有货立即返回；否则挂起到有消息 / 超时。 */
    @PostMapping(path = PULL_PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object pull(HttpServletRequest request) throws IOException {
        String traceId = traceId();
        try {
            byte[] body = readBody(request, MAX_PULL_BODY_BYTES, "拉取请求体");
            MessagePrincipal principal =
                    authenticator.fromAuthorizationHeader(request.getHeader(HttpHeaders.AUTHORIZATION));
            if (MessageAuthenticator.isAnonymous(principal)) {
                throw new MessageAuthException(ApiCode.UNAUTHORIZED.getCode(), "未提供认证令牌");
            }
            JsonNode node = body.length == 0 ? null : parse(body);
            PullRequest pull = pullService.normalize(node, MessageGateway.Transport.HTTP);
            pullService.authorize(principal, pull);

            // 限流：整请求裁决（HTTP 429 + 信封 10500，同现状）
            String ip = MessageHttp.clientIp(request);
            if (!rateLimiter.isWhitelisted(ip)) {
                MessageRateLimiter.Verdict verdict = rateLimiter.acquire("ip:" + ip,
                        "pull:" + pull.stream().code(), pull.stream().quotaPerMinute());
                if (!verdict.allowed()) {
                    return tooManyRequests(verdict);
                }
            }

            String stream = pull.stream().code();
            long started = System.nanoTime();
            CompletableFuture<PullBatch> future = pullService.fetch(principal, pull);
            if (future.isDone()) {
                PullBatch batch = future.join();
                recordPull(stream, batch, started);
                return ResponseEntity.ok(pullEnvelope(stream, batch, traceId));
            }
            // 挂起：异步 Servlet。等待器保证在 wait_ms 到点前完成，Servlet 超时只是线程池积压时的兜底
            DeferredResult<ResponseEntity<ApiResponse<?>>> deferred =
                    new DeferredResult<>(pull.waitMs() + PULL_GRACE_MS);
            deferred.onTimeout(() -> {
                PullBatch empty = PullBatch.emptyAt(pull.cursor());
                recordPull(stream, empty, started);
                deferred.setResult(ResponseEntity.ok(pullEnvelope(stream, empty, traceId)));
            });
            deferred.onError(ex -> log.warn("[Msg] 拉取挂起异常: {}", ex.toString()));
            future.whenComplete((batch, error) -> {
                if (batch != null) {
                    recordPull(stream, batch, started);
                }
                deferred.setResult(ResponseEntity.ok(
                        error != null ? messageErrors.translate(error) : pullEnvelope(stream, batch, traceId)));
            });
            return deferred;
        } catch (IOException e) {
            throw e;
        } catch (ApiException e) {
            if (e.getCode() != ApiCode.TOO_MANY_REQUESTS.getCode()) {
                return ResponseEntity.ok().body(messageErrors.translate(e));
            }
            // 挂起的拉取已到上限：与限流同口径（HTTP 429 + 信封 10500 + Retry-After）
            return tooManyRequests(new MessageRateLimiter.Verdict(false, pullService.pullCapacity(),
                    pullService.pullCapacity() - pullService.pendingPulls(), 1, System.currentTimeMillis() + 1000),
                    e.getMessage());
        } catch (RuntimeException e) {
            return ResponseEntity.ok().body(messageErrors.translate(e));
        }
    }

    /** 一次拉取完成：计时（耗时即挂起时长）+ 空返回率（§7.6）；访问日志在 DEBUG 级。 */
    private void recordPull(String stream, PullBatch batch, long started) {
        long nanos = System.nanoTime() - started;
        metrics.pull(MessageGateway.Transport.HTTP, stream, batch.isEmpty(), nanos);
        if (log.isDebugEnabled()) {
            log.debug("[Msg] pull transport=http stream={} n={} elapsed_ms={}", stream,
                    batch.messages().size(), nanos / 1_000_000);
        }
    }

    /** 拉取响应 {@code data}：{@code {stream, has_more, next_cursor, server_time, messages[]}}（与 WebSocket 同形）。 */
    static ApiResponse<Map<String, Object>> pullEnvelope(String stream, PullBatch batch, String traceId) {
        return ApiResponse.success(MessagePullService.responseData(stream, batch)).withTraceId(traceId);
    }

    private ResponseEntity<ApiResponse<?>> tooManyRequests(MessageRateLimiter.Verdict verdict) {
        return tooManyRequests(verdict, "请求过于频繁，请 " + Math.max(1, verdict.retryAfterSeconds()) + " 秒后重试");
    }

    /** HTTP 429 + 信封 10500 + {@code Retry-After}（限流与「挂起拉取已到上限」共用）。 */
    private ResponseEntity<ApiResponse<?>> tooManyRequests(MessageRateLimiter.Verdict verdict, String message) {
        int retryAfter = Math.max(1, verdict.retryAfterSeconds());
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter));
        if (includeRateLimitHeaders()) {
            headers.set("X-RateLimit-Limit", String.valueOf(verdict.limit()));
            headers.set("X-RateLimit-Remaining", "0");
            headers.set("X-RateLimit-Reset", String.valueOf(verdict.resetAtMs() / 1000));
        }
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).headers(headers)
                .body(ApiResponse.fail(ApiCode.TOO_MANY_REQUESTS, message));
    }

    private boolean includeRateLimitHeaders() {
        RateLimitProperties p = rateLimitProperties.getIfAvailable();
        return p == null || p.isIncludeHeaders();
    }

    private static String traceId() {
        String id = TraceContext.getTraceId();
        return id == null || id.isBlank() ? UUID.randomUUID().toString() : id;
    }
}
