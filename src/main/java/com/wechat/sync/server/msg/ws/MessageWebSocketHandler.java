package com.wechat.sync.server.msg.ws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wechat.sync.server.blob.BlobStorage;
import com.wechat.sync.server.blob.controller.BlobController;
import com.wechat.sync.server.msg.MessageAuthException;
import com.wechat.sync.server.msg.MessageAuthenticator;
import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageEnvelope;
import com.wechat.sync.server.msg.MessageErrors;
import com.wechat.sync.server.msg.MessageMetrics;
import com.wechat.sync.server.msg.MessageGateway;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageProperties;
import com.wechat.sync.server.msg.MessageRateLimiter;
import com.wechat.sync.server.msg.MessageStream;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.msg.pull.MessagePullService;
import com.wechat.sync.server.msg.pull.PullBatch;
import com.wechat.sync.server.msg.pull.PullRequest;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import fun.commons.framework4j.web.ApiResponse;
import fun.commons.framework4j.web.TraceContext;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.PongMessage;
import org.springframework.web.socket.SubProtocolCapable;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@code GET /v1/ws}：同一套消息体的帧化传输（MESSAGE_API_DESIGN §6.3）。
 *
 * <p>连接上只有三种客户端帧：首帧鉴权 {@code session.open}、取件 {@code pull}、请求信封
 * （等价于推送一条）。回执与下发都是服务端帧；没有外层 {@code ApiResponse}——HTTP 的外层信封只是批容器。
 *
 * <p>规则逐条对应 §6.3：
 * <ol>
 *   <li>连接后 {@code auth-timeout-ms} 内必须收到 {@code session.open}，否则 4408；此前的其它帧 4401；
 *       超过 {@code max_frame_bytes} 的帧以 1009 关闭（容器缓冲上限即 max_frame_bytes）；</li>
 *   <li>请求帧按到达顺序逐条处理并回执；{@code pull} 帧挂起（登记 future 后立即返回），不阻塞其后的帧；</li>
 *   <li>一个会话同一时刻每条流只能有一个待决 {@code pull}，重复 → 回执 10402；</li>
 *   <li>下发只出现在 {@code pull} 回执里，没有待决 {@code pull} 时服务端不主动下发；</li>
 *   <li>按 {@code heartbeat_interval_ms} 发 Ping，连续两次没有 Pong 以 1001 关闭；</li>
 *   <li>同一主体并发会话数上限，超出 4409；</li>
 *   <li>令牌生命周期见 §7.1：按 {@code renew-interval-ms} 复验并续闲置窗口，硬上限到期 / 被吊销以 4401 关闭。</li>
 * </ol>
 *
 * <p>线程上下文：帧在自己的线程上处理，每帧生成一个 {@code trace_id}；业务调用所需的
 * {@code TokenContext} 由 {@link MessagePrincipal#call} 按会话主体绑定，处理后清理。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MessageWebSocketHandler extends AbstractWebSocketHandler implements SubProtocolCapable {

    /** 子协议名（§6.3）。 */
    public static final String SUB_PROTOCOL = "wxsync.v1";

    /** 4401 未认证 / 凭据失效 / 被吊销 */
    static final int CLOSE_UNAUTHORIZED = 4401;
    /** 4403 主体无权 */
    static final int CLOSE_FORBIDDEN = 4403;
    /** 4408 认证超时 */
    static final int CLOSE_AUTH_TIMEOUT = 4408;
    /** 4409 并发会话超限 */
    static final int CLOSE_TOO_MANY_SESSIONS = 4409;
    /**
     * 帧超过 max_frame_bytes：以标准关闭码 1009（Message Too Big，RFC 6455 §7.4.1）关闭。容器的消息缓冲上限
     * 与 max_frame_bytes 配成同一个值，超限帧由容器直接拒收并关闭，根本不会被整帧读进内存；
     * 处理器侧的同名检查是同一口径的兜底（容器上限被另行调大时仍然成立）。
     */
    static final int CLOSE_FRAME_TOO_LARGE = CloseStatus.TOO_BIG_TO_PROCESS.getCode();
    /** 4429 会话级限流 */
    static final int CLOSE_RATE_LIMITED = 4429;

    private static final int WINDOW_MS = 60_000;
    private static final int BLOB_CHUNK_BYTES = 256 * 1024;

    private final MessageGateway gateway;
    private final MessageAuthenticator authenticator;
    private final MessageCodec codec;
    private final MessageErrors messageErrors;
    private final MessagePullService pullService;
    private final MessageRateLimiter rateLimiter;
    private final MessageProperties properties;
    private final BlobController blobController;
    private final MessageMetrics metrics;

    /** 定时器：认证超时 / 心跳 / 续期（守护线程，停机即回收）。 */
    private final ScheduledExecutorService timer = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "msg-ws-timer");
        t.setDaemon(true);
        return t;
    });

    /** 连接表（会话 id → 连接状态）与每主体并发会话计数。 */
    private final Map<String, WsConnection> connections = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> sessionsPerSubject = new ConcurrentHashMap<>();

    @Override
    public List<String> getSubProtocols() {
        return List.of(SUB_PROTOCOL);
    }

    /** 连接数 / 会话数挂到运行指标上（量表，§7.6）。 */
    @PostConstruct
    void bindMetrics() {
        metrics.wsSessions(this::connectionCount, this::authenticatedSessionCount);
    }

    // ================================================================== 连接生命周期

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        WebSocketSession safe = new ConcurrentWebSocketSessionDecorator(session, 10_000,
                (int) Math.min(Math.max(2L * properties.getWs().getMaxFrameBytes(), 1L << 20), Integer.MAX_VALUE));
        WsConnection conn = new WsConnection(safe, clientIp(session));
        connections.put(session.getId(), conn);
        long timeout = Math.max(1000L, properties.getWs().getAuthTimeoutMs());
        conn.authTimer = timer.schedule(() -> {
            if (!conn.isAuthenticated()) {
                close(conn, CLOSE_AUTH_TIMEOUT, "auth timeout");
            }
        }, timeout, TimeUnit.MILLISECONDS);
        log.info("[Ws] 连接建立 id={} remote={}", session.getId(), session.getRemoteAddress());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        WsConnection conn = connections.remove(session.getId());
        if (conn == null) {
            return;
        }
        release(conn);
        log.info("[Ws] 连接关闭 id={} code={} subject={}", session.getId(), status.getCode(),
                conn.principal == null ? "-" : conn.principal.label());
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        WsConnection conn = connections.get(session.getId());
        String name = exception.getClass().getSimpleName();
        boolean oversize = name.contains("Limit") || name.contains("TooBig") || name.contains("Decoding");
        log.warn("[Ws] 传输错误 id={} {}: {}", session.getId(), name, exception.getMessage());
        if (conn != null) {
            close(conn, oversize ? CLOSE_FRAME_TOO_LARGE : CloseStatus.GOING_AWAY.getCode(),
                    oversize ? "frame too large" : "transport error");
        }
    }

    /** 释放连接资源：取消定时任务、清待决状态、归还并发会话名额（幂等）。 */
    private void release(WsConnection conn) {
        conn.closed = true;
        cancel(conn.authTimer);
        cancel(conn.heartbeatTimer);
        cancel(conn.renewTimer);
        conn.pendingPulls.clear();
        conn.pendingBlobPut = null;
        if (conn.released.compareAndSet(false, true) && conn.principal != null) {
            sessionsPerSubject.computeIfPresent(conn.principal.scope(), (k, n) -> {
                n.decrementAndGet();
                return n.get() <= 0 ? null : n;
            });
        }
    }

    private static void cancel(ScheduledFuture<?> handle) {
        if (handle != null) {
            handle.cancel(false);
        }
    }

    private void close(WsConnection conn, int code, String reason) {
        if (conn.closed) {
            return;
        }
        conn.closed = true;
        try {
            conn.session.close(new CloseStatus(code, reason == null ? "" : reason));
        } catch (IOException e) {
            log.debug("[Ws] 关闭连接失败: {}", e.toString());
        }
        // 容器随后会回调 afterConnectionClosed；对端已断开时不会有回调，这里兜底释放
        release(conn);
    }

    /** 客户端 IP（次序同 HTTP：XFF 首段 → X-Real-IP → remoteAddr）。 */
    private static String clientIp(WebSocketSession session) {
        HttpHeaders headers = session.getHandshakeHeaders();
        String xff = headers.getFirst("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            String ip = (comma > 0 ? xff.substring(0, comma) : xff).trim();
            if (!ip.isEmpty()) {
                return ip;
            }
        }
        String realIp = headers.getFirst("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return session.getRemoteAddress() == null || session.getRemoteAddress().getAddress() == null
                ? "unknown" : session.getRemoteAddress().getAddress().getHostAddress();
    }

    // ================================================================== 入站帧

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        WsConnection conn = connections.get(session.getId());
        if (conn == null || conn.closed) {
            return;
        }
        if (message.getPayloadLength() > properties.getWs().getMaxFrameBytes()) {
            close(conn, CLOSE_FRAME_TOO_LARGE, "frame exceeds max_frame_bytes");
            return;
        }
        if (!admitFrame(conn)) {
            close(conn, CLOSE_RATE_LIMITED, "session frame rate exceeded");
            return;
        }
        String traceId = UUID.randomUUID().toString();
        TraceContext.setTraceId(traceId);
        try {
            JsonNode frame;
            try {
                frame = codec.parse(message.getPayload());
                if (!frame.isObject()) {
                    throw new IOException("not an object");
                }
            } catch (IOException | RuntimeException e) {
                // 帧无法解析：按保留类型 invalid 回执（未认证时按规则 1 关闭）
                if (conn.isAuthenticated()) {
                    send(conn, gateway.replyTo(null, MessageType.INVALID, context(conn, traceId),
                            ApiCode.BODY_FORMAT_ERROR.getCode(), "帧不是合法的信封 JSON", null, null));
                } else {
                    close(conn, CLOSE_UNAUTHORIZED, "session.open required");
                }
                return;
            }
            String type = text(frame, "type");
            if (!conn.isAuthenticated()) {
                if (!MessageType.SESSION_OPEN.equals(type)) {
                    close(conn, CLOSE_UNAUTHORIZED, "session.open required");
                    return;
                }
                open(conn, frame, traceId);
                return;
            }
            abandonStaleBlobPut(conn, traceId);
            switch (type == null ? "" : type) {
                case MessageType.SESSION_OPEN -> open(conn, frame, traceId);
                case MessageType.PULL -> pull(conn, frame, traceId);
                default -> request(conn, frame, traceId);
            }
        } finally {
            TraceContext.clear();
        }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) throws Exception {
        WsConnection conn = connections.get(session.getId());
        if (conn == null || conn.closed) {
            return;
        }
        if (!conn.isAuthenticated()) {
            close(conn, CLOSE_UNAUTHORIZED, "session.open required");
            return;
        }
        if (message.getPayloadLength() > properties.getWs().getMaxFrameBytes()) {
            close(conn, CLOSE_FRAME_TOO_LARGE, "frame exceeds max_frame_bytes");
            return;
        }
        if (!admitFrame(conn)) {
            close(conn, CLOSE_RATE_LIMITED, "session frame rate exceeded");
            return;
        }
        JsonNode pending = conn.pendingBlobPut;
        String traceId = conn.pendingBlobTraceId;
        conn.pendingBlobPut = null;
        if (pending == null) {
            // 二进制帧只跟在 blob.put 文本帧之后（§6.4）；别处出现即协议错误
            close(conn, CloseStatus.NOT_ACCEPTABLE.getCode(), "unexpected binary frame");
            return;
        }
        TraceContext.setTraceId(traceId == null ? UUID.randomUUID().toString() : traceId);
        try {
            ByteBuffer payload = message.getPayload();
            byte[] bytes = new byte[payload.remaining()];
            payload.get(bytes);
            JsonNode data = pending.get("data");
            if (!(data instanceof ObjectNode object)) {
                send(conn, reject(request(pending), context(conn, traceId),
                        new ApiException(ApiCode.PARAM_FORMAT_ERROR, "blob.put 的 data 必须是 JSON 对象")));
                return;
            }
            object.put("content_base64", Base64.getEncoder().encodeToString(bytes));
            request(conn, pending, traceId);
        } finally {
            TraceContext.clear();
        }
    }

    @Override
    protected void handlePongMessage(WebSocketSession session, PongMessage message) {
        WsConnection conn = connections.get(session.getId());
        if (conn != null) {
            conn.missedPongs.set(0);
        }
    }

    /**
     * 上一个 {@code blob.put} 还在等二进制帧，却又来了别的文本帧（客户端违反了「期间不得插入其它帧」）：
     * 那条 {@code blob.put} 以 10101 结案，保证「每条请求恰好一条回执」。
     */
    private void abandonStaleBlobPut(WsConnection conn, String traceId) {
        JsonNode stale = conn.pendingBlobPut;
        if (stale == null) {
            return;
        }
        conn.pendingBlobPut = null;
        send(conn, reject(request(stale), context(conn, traceId),
                new ApiException(ApiCode.PARAM_MISSING, "等待二进制帧期间收到了其它帧，blob.put 未收到字节")));
    }

    /** 会话级帧预算（每分钟），超出返回 false（调用方以 4429 关闭）。 */
    private boolean admitFrame(WsConnection conn) {
        long now = System.currentTimeMillis();
        if (now - conn.windowStartMs >= WINDOW_MS) {
            conn.windowStartMs = now;
            conn.framesInWindow.set(0);
        }
        int limit = properties.getWs().getMaxFramesPerMinute();
        return limit <= 0 || conn.framesInWindow.incrementAndGet() <= limit;
    }

    // ================================================================== session.open

    /**
     * 首帧鉴权（或已认证会话的续接）。令牌错误照常回执（码同 HTTP），随后关闭连接。
     * 续接时主体必须与原会话相同（否则 10300，原会话不受影响）。
     */
    private void open(WsConnection conn, JsonNode frame, String traceId) {
        MessageGateway.Context ctx = context(conn, traceId);
        String mid = text(frame, "mid");
        JsonNode data = frame.get("data");
        String token = data != null && data.isObject() ? text(data, "token") : null;
        MessagePrincipal fresh;
        try {
            fresh = token == null || token.isBlank() ? MessagePrincipal.ANONYMOUS : authenticator.authenticate(token);
            if (MessageAuthenticator.isAnonymous(fresh)) {
                throw new MessageAuthException(ApiCode.UNAUTHORIZED.getCode(), "未提供认证令牌");
            }
            if (conn.isAuthenticated() && !MessageAuthenticator.sameSubject(conn.principal, fresh)) {
                throw new MessageAuthException(ApiCode.FORBIDDEN.getCode(), "续接会话的主体必须与原会话相同");
            }
        } catch (MessageAuthException e) {
            send(conn, gateway.replyOf(request(frame), ctx, messageErrors.translate(e)));
            if (conn.isAuthenticated()) {
                return;         // 已认证会话的续接失败：只回执，原会话不受影响
            }
            // 防在线猜令牌（§7.7）：失败按 IP 限次，超限以 4429 关闭
            boolean allowed = rateLimiter.isWhitelisted(conn.ip) || rateLimiter.acquire("ip:" + conn.ip,
                    "ws:session-open-fail", properties.getWs().getSessionOpenFailuresPerMinute()).allowed();
            close(conn, allowed ? CLOSE_UNAUTHORIZED : CLOSE_RATE_LIMITED, "authentication failed");
            return;
        }
        if (fresh.is(MessagePrincipal.Kind.CLIENT_REFRESH)) {
            // refresh 令牌只能发 auth.refresh，没有任何流与常驻能力，不值得占一条会话
            send(conn, reject(request(frame), ctx,
                    new ApiException(ApiCode.FORBIDDEN, "refresh 令牌不能建立会话（只能发送 auth.refresh）")));
            close(conn, CLOSE_FORBIDDEN, "refresh token cannot open a session");
            return;
        }
        if (!conn.isAuthenticated() && !acquireSlot(fresh)) {
            send(conn, gateway.replyTo(mid, MessageType.SESSION_OPEN, ctx, CLOSE_TOO_MANY_SESSIONS,
                    "并发会话超限（上限 " + properties.getWs().getMaxSessionsPerSubject() + "）", null, null));
            close(conn, CLOSE_TOO_MANY_SESSIONS, "too many sessions for subject");
            return;
        }
        cancel(conn.authTimer);
        conn.authTimer = null;
        boolean first = !conn.isAuthenticated();
        conn.principal = fresh;
        conn.token = token;
        if (first) {
            startHeartbeat(conn);
            startRenew(conn);
        }
        ObjectNode body = codec.object();
        body.set("roles", codec.toJson(roles(fresh)));
        body.put("expires_at", fresh.expireAtIso());
        body.put("server_time", OffsetDateTime.now().toString());
        body.put("heartbeat_interval_ms", properties.getWs().getHeartbeatIntervalMs());
        body.put("max_frame_bytes", properties.getWs().getMaxFrameBytes());
        send(conn, gateway.replyTo(mid, MessageType.SESSION_OPEN, ctx, ApiCode.SUCCESS.getCode(),
                ApiCode.SUCCESS.getMessage(), body, null));
        if (first) {
            log.info("[Ws] 会话建立 subject={} expires_at={}", fresh.label(), fresh.expireAtIso());
        }
    }

    /** 占并发会话名额；超限返回 false（不占用名额）。 */
    private boolean acquireSlot(MessagePrincipal principal) {
        int max = properties.getWs().getMaxSessionsPerSubject();
        if (max <= 0) {
            return true;
        }
        AtomicInteger n = sessionsPerSubject.computeIfAbsent(principal.scope(), k -> new AtomicInteger());
        if (n.incrementAndGet() > max) {
            n.decrementAndGet();
            return false;
        }
        return true;
    }

    /** 会话主体携带的角色（令牌 claims.roles；非 JWT 主体按类别给一个）。 */
    private static List<String> roles(MessagePrincipal principal) {
        Object roles = principal.claims().get("roles");
        if (roles instanceof Collection<?> c) {
            List<String> out = new ArrayList<>(c.size());
            for (Object r : c) {
                out.add(String.valueOf(r));
            }
            return out;
        }
        return List.of(principal.kind().name().toLowerCase(Locale.ROOT));
    }

    // ================================================================== 定时：心跳与续期

    private void startHeartbeat(WsConnection conn) {
        long interval = Math.max(1000L, properties.getWs().getHeartbeatIntervalMs());
        conn.heartbeatTimer = timer.scheduleAtFixedRate(() -> ping(conn), interval, interval, TimeUnit.MILLISECONDS);
    }

    /** 每个节拍：先看硬上限，再发 Ping；连续两次没有 Pong 以 1001 关闭。 */
    private void ping(WsConnection conn) {
        if (conn.closed) {
            return;
        }
        MessagePrincipal p = conn.principal;
        if (p != null && p.expireAt() > 0 && Instant.now().getEpochSecond() >= p.expireAt()) {
            close(conn, CLOSE_UNAUTHORIZED, "token expired");
            return;
        }
        if (conn.missedPongs.incrementAndGet() > 2) {
            close(conn, CloseStatus.GOING_AWAY.getCode(), "heartbeat lost");
            return;
        }
        try {
            ByteBuffer payload = ByteBuffer.allocate(8).putLong(System.nanoTime()).flip();
            conn.session.sendMessage(new PingMessage(payload));
        } catch (IOException e) {
            close(conn, CloseStatus.GOING_AWAY.getCode(), "ping failed");
        }
    }

    private void startRenew(WsConnection conn) {
        long interval = Math.max(1000L, properties.getWs().getRenewIntervalMs());
        conn.renewTimer = timer.scheduleAtFixedRate(() -> renew(conn), interval, interval, TimeUnit.MILLISECONDS);
    }

    /**
     * 会话凭据复验（§7.1 规则 1 / 3）：重新走一遍令牌校验——Redis 会话的闲置窗口因此续满
     * （等价于客户端一直在轮询）；令牌被吊销 / 会话被踢则 4401 关闭。管理台固定串主体在这里
     * 拿到的可能是刚重签的新 JWT，对客户端无感。
     */
    private void renew(WsConnection conn) {
        if (conn.closed) {
            return;
        }
        try {
            MessagePrincipal fresh = authenticator.authenticate(conn.token);
            if (MessageAuthenticator.isAnonymous(fresh)
                    || !MessageAuthenticator.sameSubject(conn.principal, fresh)) {
                close(conn, CLOSE_UNAUTHORIZED, "credential revoked");
                return;
            }
            conn.principal = fresh;
        } catch (RuntimeException e) {
            close(conn, CLOSE_UNAUTHORIZED, "credential invalid");
        }
    }

    // ================================================================== pull 帧

    /** 取件帧：规范化 → 鉴权 → 限流 → 每流一个待决 → 取件（可能挂起，完成后在本帧的上下文里回执）。 */
    private void pull(WsConnection conn, JsonNode frame, String traceId) {
        MessageEnvelope request = request(frame);
        MessageGateway.Context ctx = context(conn, traceId);
        try {
            PullRequest pull = pullService.normalize(frame.get("data"), MessageGateway.Transport.WEBSOCKET);
            pullService.authorize(conn.principal, pull);
            String stream = pull.stream().code();
            MessageRateLimiter.Verdict verdict = rateLimiter.acquire(conn.principal.scope(),
                    "pull:" + stream, pull.stream().quotaPerMinute());
            if (!verdict.allowed()) {
                send(conn, gateway.replyTo(request.mid(), MessageType.PULL, ctx,
                        ApiCode.TOO_MANY_REQUESTS.getCode(),
                        "请求过于频繁，请 " + Math.max(1, verdict.retryAfterSeconds()) + " 秒后重试", null, null));
                return;
            }
            if (conn.pendingPulls.putIfAbsent(pull.stream(), request.mid()) != null) {
                send(conn, gateway.replyTo(request.mid(), MessageType.PULL, ctx,
                        ApiCode.STATE_CONFLICT.getCode(), "该流已有一个待决的 pull（每条流同时只允许一个）", null, null));
                return;
            }
            long started = System.nanoTime();
            CompletableFuture<PullBatch> future = pullService.fetch(conn.principal, pull);
            if (future.isDone()) {
                conn.pendingPulls.remove(pull.stream(), request.mid());
                PullBatch batch = future.join();
                metrics.pull(MessageGateway.Transport.WEBSOCKET, stream, batch.isEmpty(),
                        System.nanoTime() - started);
                send(conn, pullReply(request, ctx, stream, batch));
                return;
            }
            future.whenComplete((batch, error) -> {
                conn.pendingPulls.remove(pull.stream(), request.mid());
                if (batch != null) {
                    metrics.pull(MessageGateway.Transport.WEBSOCKET, stream, batch.isEmpty(),
                            System.nanoTime() - started);
                }
                if (conn.closed) {
                    return;         // 连接已断：认领结果无人接收，租约到期由巡检回队
                }
                TraceContext.setTraceId(traceId);
                try {
                    send(conn, error != null ? gateway.replyOf(request, ctx, messageErrors.translate(error))
                            : pullReply(request, ctx, stream, batch));
                } finally {
                    TraceContext.clear();
                }
            });
        } catch (RuntimeException e) {
            send(conn, gateway.replyOf(request, ctx, messageErrors.translate(e)));
        }
    }

    private MessageEnvelope pullReply(MessageEnvelope request, MessageGateway.Context ctx, String stream,
                                      PullBatch batch) {
        return gateway.replyTo(request.mid(), MessageType.PULL, ctx, ApiCode.SUCCESS.getCode(),
                ApiCode.SUCCESS.getMessage(), codec.toJson(MessagePullService.responseData(stream, batch)), null);
    }

    // ================================================================== 请求帧

    /** 请求帧 = 推送一条：回执与 HTTP 同一条消息的回执在业务字段上完全一致。 */
    private void request(WsConnection conn, JsonNode frame, String traceId) {
        MessageGateway.Context ctx = context(conn, traceId);
        long started = System.nanoTime();
        try {
            String type = text(frame, "type");
            if (MessageType.BLOB_PUT.code().equals(type) && !hasContentBase64(frame)) {
                // 字节走二进制帧：先挂起这一帧，下一个二进制帧到达后再推送
                conn.pendingBlobPut = frame;
                conn.pendingBlobTraceId = traceId;
                return;
            }
            MessageEnvelope reply = gateway.pushOne(conn.principal, ctx, frame).replies().get(0);
            // 回执只发一条：二进制通道发不出去（超限 / 文件已不在）时，发的是拒绝回执而不是成功回执
            BlobReply out = withBinaryBlob(frame, reply, ctx);
            send(conn, out.reply());
            if (out.file() != null) {
                sendBlob(conn, out.file().path(), out.file().size());
            }
        } catch (IOException e) {
            close(conn, CloseStatus.GOING_AWAY.getCode(), "blob send failed");
        } catch (RuntimeException e) {
            // 整条未处理（网关在逐条记账之前就抛了）：在这里补记，保证「每个请求帧恰好一次计时」
            MessageEnvelope rejected = gateway.replyOf(request(frame), ctx, messageErrors.translate(e));
            metrics.push(MessageGateway.Transport.WEBSOCKET, text(frame, "type"), rejected.code(), null,
                    System.nanoTime() - started);
            send(conn, rejected);
        }
    }

    private static boolean hasContentBase64(JsonNode frame) {
        JsonNode data = frame.get("data");
        JsonNode content = data == null ? null : data.get("content_base64");
        return content != null && content.isTextual() && !content.asText().isEmpty();
    }

    /**
     * {@code blob.get} 且 {@code data.binary=true} 的出口：回执之后紧随二进制帧（分片发送，期间不插入其它数据帧）。
     * blob 超过 {@code max-binary-blob-bytes}，或在回执与发送之间已不存在时，改用拒绝回执——一条请求仍然只有一条回执。
     */
    private record BlobReply(MessageEnvelope reply, BlobStorage.BlobFile file) {
    }

    private BlobReply withBinaryBlob(JsonNode frame, MessageEnvelope reply, MessageGateway.Context ctx) {
        JsonNode data = frame.get("data");
        boolean binaryGet = MessageType.BLOB_GET.code().equals(text(frame, "type")) && reply.isOk()
                && data != null && data.path("binary").asBoolean(false);
        if (!binaryGet) {
            return new BlobReply(reply, null);
        }
        MessageEnvelope original = MessageEnvelope.request(reply.replyTo(), MessageType.BLOB_GET.code(), null, null);
        try {
            BlobStorage.BlobFile file = blobController.locate(text(reply.data() instanceof JsonNode node ? node : null, "sha256"));
            long cap = properties.getWs().getMaxBinaryBlobBytes();
            if (file.size() > cap) {
                return new BlobReply(reject(original, ctx, new ApiException(ApiCode.FILE_SIZE_EXCEED,
                        "blob 超过 WebSocket 二进制通道上限 " + cap + " 字节，请改用 GET /v1/blobs/{sha256}")), null);
            }
            return new BlobReply(reply, file);
        } catch (ApiException e) {
            return new BlobReply(reject(original, ctx, e), null);
        }
    }

    private void sendBlob(WsConnection conn, Path path, long size) throws IOException {
        synchronized (conn.sendLock) {
            if (conn.closed) {
                return;
            }
            try (InputStream in = Files.newInputStream(path)) {
                if (size == 0) {
                    conn.session.sendMessage(new BinaryMessage(new byte[0], true));
                    return;
                }
                byte[] buffer = new byte[(int) Math.min(BLOB_CHUNK_BYTES, size)];
                long remaining = size;
                int read;
                while ((read = in.read(buffer)) != -1 && remaining > 0) {
                    remaining -= read;
                    conn.session.sendMessage(new BinaryMessage(buffer, 0, read, remaining <= 0));
                }
            }
        }
    }

    /** 业务异常 → 回执（与 HTTP 同码同 error[]）。 */
    private MessageEnvelope reject(MessageEnvelope request, MessageGateway.Context ctx, ApiException e) {
        return gateway.replyOf(request, ctx, messageErrors.translate(e));
    }

    // ================================================================== 出站

    private void send(WsConnection conn, MessageEnvelope envelope) {
        send(conn, codec.write(envelope));
    }

    private void send(WsConnection conn, String json) {
        if (conn.closed) {
            return;
        }
        synchronized (conn.sendLock) {
            try {
                conn.session.sendMessage(new TextMessage(json));
            } catch (IOException e) {
                log.debug("[Ws] 发送失败，关闭连接: {}", e.toString());
                close(conn, CloseStatus.GOING_AWAY.getCode(), "send failed");
            }
        }
    }

    private static MessageGateway.Context context(WsConnection conn, String traceId) {
        MessagePrincipal principal = conn.principal;
        return new MessageGateway.Context(MessageGateway.Transport.WEBSOCKET, traceId,
                principal == null ? null : principal.scope(), null);
    }

    private static MessageEnvelope request(JsonNode frame) {
        return MessageEnvelope.request(text(frame, "mid"), text(frame, "type"), text(frame, "ts"), frame.get("data"));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    /** 当前连接数（含尚未完成 {@code session.open} 的）。 */
    public int connectionCount() {
        return connections.size();
    }

    /** 已通过 {@code session.open} 的会话数（运行指标 {@code wxsync.msg.ws.sessions}）。 */
    public int authenticatedSessionCount() {
        int n = 0;
        for (WsConnection conn : connections.values()) {
            if (conn.isAuthenticated()) {
                n++;
            }
        }
        return n;
    }

    /** 停机：关闭全部连接（客户端退避重连，已认领的租约不受影响，§6.3 规则 7）。 */
    @PreDestroy
    public void shutdown() {
        for (WsConnection conn : new ArrayList<>(connections.values())) {
            close(conn, CloseStatus.GOING_AWAY.getCode(), "server shutting down");
        }
        timer.shutdownNow();
    }
}
