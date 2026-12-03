package com.wechat.sync.server.msg.ws;

import com.fasterxml.jackson.databind.JsonNode;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageStream;
import org.springframework.web.socket.WebSocketSession;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一条 WebSocket 连接的服务端状态（握手后建立，关闭时作废）。
 *
 * <p>线程模型：容器线程回调、等待器 worker 线程（{@code pull} 完成）、定时器线程（Ping / 续期）
 * 都会碰同一个连接。发送一律经 {@link #sendLock} 串行化并走 {@code ConcurrentWebSocketSessionDecorator}；
 * 可变字段只用 volatile / 原子类 / 并发容器，状态迁移只有两处（认证成功、关闭）且各自幂等。
 */
final class WsConnection {

    /** 发送锁：保证「回执之后紧随二进制帧」「二进制分片之间不插入其它数据帧」。 */
    final Object sendLock = new Object();

    /** 已包装为并发安全的会话（跨线程发送）。 */
    final WebSocketSession session;

    /** 客户端 IP（鉴权失败限次用）。 */
    final String ip;

    /** 会话主体；{@code session.open} 成功前为 null。 */
    volatile MessagePrincipal principal;

    /** 客户端出示的原始令牌（管理台固定串或 JWT），续期复验时重新解析。 */
    volatile String token;

    /** 每条流至多一个待决 {@code pull}：流 → 该帧的 mid。 */
    final Map<MessageStream, String> pendingPulls = new ConcurrentHashMap<>();

    /** 等待二进制字节的 {@code blob.put} 帧（之后到达的第一个二进制帧属于它）。 */
    volatile JsonNode pendingBlobPut;
    volatile String pendingBlobTraceId;

    /** 关闭标记：关闭后的回调一律空转。 */
    volatile boolean closed;

    /** 并发会话计数只在首次关闭时归还一次。 */
    final AtomicBoolean released = new AtomicBoolean(false);

    /** 心跳：连续漏掉的 Pong 数（每次 Ping +1，收到 Pong 归零）。 */
    final AtomicInteger missedPongs = new AtomicInteger();

    /** 会话级帧预算：窗口起点与窗口内帧数。 */
    volatile long windowStartMs = System.currentTimeMillis();
    final AtomicInteger framesInWindow = new AtomicInteger();

    /** 定时任务句柄（认证超时 / 心跳 / 续期）。 */
    volatile ScheduledFuture<?> authTimer;
    volatile ScheduledFuture<?> heartbeatTimer;
    volatile ScheduledFuture<?> renewTimer;

    WsConnection(WebSocketSession session, String ip) {
        this.session = session;
        this.ip = ip;
    }

    boolean isAuthenticated() {
        return principal != null;
    }
}
