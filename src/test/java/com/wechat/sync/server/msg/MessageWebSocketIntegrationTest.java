package com.wechat.sync.server.msg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wechat.sync.server.msg.ws.MessageWebSocketHandler;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * {@code GET /v1/ws} 端到端（真实 Servlet 容器 + JDK 内建 WebSocket 客户端）：握手与子协议、
 * 首帧鉴权、请求帧与 HTTP 回执等价、{@code pull} 帧（含挂起唤醒、每流一个待决）、
 * 会话上限与续接、凭据吊销、二进制 blob 通道、协议错误与连接级限制、服务端心跳
 * （MESSAGE_API_DESIGN §6.3 / §6.4 / §7.1）。关闭码：4401 / 4403 / 4408 / 4409 / 4429 是本接口的私有段，
 * 超限帧用标准的 1009，协议违规用标准的 1003。
 *
 * <p>连接级的时间参数在这里调短（认证超时 0.7 秒、心跳 / 续期 1 秒、帧预算 40 / 分钟），
 * 否则这些断言要等默认的 10 秒 / 10 分钟。这是唯一需要真实容器的测试类，所以单独起一个上下文。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.test.context.failure.threshold=2",
        "wx-sync.msg.ws.auth-timeout-ms=700",
        "wx-sync.msg.ws.heartbeat-interval-ms=1000",
        "wx-sync.msg.ws.renew-interval-ms=1000",
        "wx-sync.msg.ws.max-frames-per-minute=40",
        "wx-sync.msg.ws.max-binary-blob-bytes=2097152"})
class MessageWebSocketIntegrationTest extends MessageIntegrationSupport {

    /** 连接已关闭的标记（放进收件箱，代替帧）。 */
    private static final Object CLOSED = new Object();

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newBuilder().build();
    private final List<WsClient> opened = new ArrayList<>();

    @BeforeAll
    @AfterAll
    void purgeTestData() throws Exception {
        purge();
    }

    // ================================================================== 握手与首帧

    @Test
    void sessionOpenIsTheFirstFrameAndEchoesSessionParameters() throws Exception {
        String admin = admin();
        String mid = "ws-" + uid() + uid();
        try (WsClient ws = connect(null)) {
            assertThat(ws.socket().getSubprotocol()).as("服务端选定子协议").isEqualTo("wxsync.v1");
            ws.send(frame(mid, "session.open", obj("token", admin)));

            JsonNode reply = ws.nextJson(5_000);
            assertThat(reply.path("v").asInt()).isEqualTo(1);
            assertThat(reply.path("type").asText()).isEqualTo("session.open");
            assertThat(reply.path("reply_to").asText()).isEqualTo(mid);
            assertThat(reply.path("code").asInt()).isZero();
            assertThat(reply.path("message").asText()).isEqualTo("操作成功");
            assertThat(reply.path("trace_id").asText()).isNotBlank();
            assertThat(reply.has("error")).isFalse();
            assertThat(reply.has("seq")).isFalse();
            JsonNode data = reply.path("data");
            assertThat(fieldNames(data)).containsExactlyInAnyOrder(
                    "roles", "expires_at", "server_time", "heartbeat_interval_ms", "max_frame_bytes");
            assertThat(data.path("roles")).extracting(JsonNode::asText).containsExactly("admin");
            assertThat(data.path("expires_at").asText()).isNotBlank();
            assertThat(data.path("server_time").asText()).isNotBlank();
            assertThat(data.path("heartbeat_interval_ms").asInt()).isEqualTo(1000);
            assertThat(data.path("max_frame_bytes").asInt()).isEqualTo(properties.getWs().getMaxFrameBytes());

            // 各类主体都能建立会话，roles 随之
            Client client = client();
            try (WsClient asClient = open(client.accessToken())) {
                assertThat(asClient.sessionOpenReply().path("data").path("roles").get(0).asText()).isEqualTo("client");
            }
            JsonNode consumer = pushData(bearer(admin), "consumer.create",
                    "{\"name\":\"" + NAME_PREFIX + "ws_" + uid() + "\",\"enable_poll\":true,\"enable_webhook\":false}");
            try (WsClient asConsumer = open(consumer.path("poll_token").asText())) {
                assertThat(asConsumer.sessionOpenReply().path("data").path("roles").get(0).asText()).isEqualTo("consumer");
            }
            try (WsClient asStatic = open("wxbot-admin-2026")) {
                JsonNode staticReply = asStatic.sessionOpenReply();
                assertThat(staticReply.path("code").asInt()).as("管理台固定串同样可用").isZero();
                assertThat(staticReply.path("data").path("expires_at").isNull())
                        .as("固定串由服务端透明重签：没有硬上限").isTrue();
            }
        }
    }

    @Test
    void unauthenticatedConnectionsAreClosedWithTheDocumentedCodes() throws Exception {
        // 首帧不是 session.open → 4401
        try (WsClient ws = connect(null)) {
            ws.send(frame("ws-" + uid() + uid(), "status.get", null));
            ws.awaitClose(5_000);
            assertThat(ws.closeCode()).isEqualTo(4401);
        }
        // 首帧无法解析 → 4401
        try (WsClient ws = connect(null)) {
            ws.socket().sendText("not json", true).join();
            ws.awaitClose(5_000);
            assertThat(ws.closeCode()).isEqualTo(4401);
        }
        // 一直不发帧 → 认证超时 4408
        long started = System.nanoTime();
        try (WsClient ws = connect(null)) {
            ws.awaitClose(5_000);
            assertThat(ws.closeCode()).isEqualTo(4408);
            assertThat((System.nanoTime() - started) / 1_000_000).as("按 auth-timeout-ms 关闭").isBetween(400L, 4000L);
        }
        // 令牌无效：先回执（码同 HTTP），再 4401
        try (WsClient ws = connect(null)) {
            String mid = "ws-" + uid() + uid();
            ws.send(frame(mid, "session.open", obj("token", "no-such-token")));
            JsonNode reply = ws.nextJson(5_000);
            assertThat(reply.path("type").asText()).isEqualTo("session.open");
            assertThat(reply.path("reply_to").asText()).isEqualTo(mid);
            assertThat(reply.path("code").asInt()).as("非 JWT 形态按 consumer_token 校验：无效 → 10300").isEqualTo(10300);
            assertThat(reply.path("data").isNull()).isTrue();
            ws.awaitClose(5_000);
            assertThat(ws.closeCode()).isEqualTo(4401);
        }
        // 不带令牌 → 10200 + 4401
        try (WsClient ws = connect(null)) {
            ws.send(frame("ws-" + uid() + uid(), "session.open", null));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isEqualTo(10200);
            ws.awaitClose(5_000);
            assertThat(ws.closeCode()).isEqualTo(4401);
        }
        // refresh 令牌：10300 + 4403
        String refresh = client().refreshToken();
        try (WsClient ws = connect(null)) {
            ws.send(frame("ws-" + uid() + uid(), "session.open", obj("token", refresh)));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isEqualTo(10300);
            ws.awaitClose(5_000);
            assertThat(ws.closeCode()).isEqualTo(4403);
        }
    }

    @Test
    void guessingTokensIsThrottledPerClientIp() throws Exception {
        String ip = "203.0.113." + (1 + new SecureRandom().nextInt(200));
        int limit = properties.getWs().getSessionOpenFailuresPerMinute();
        Integer closedAt = null;
        for (int attempt = 1; attempt <= limit + 2 && closedAt == null; attempt++) {
            try (WsClient ws = connect(ip)) {
                ws.send(frame("ws-" + uid() + uid(), "session.open", obj("token", "wrong-" + attempt)));
                assertThat(ws.nextJson(5_000).path("code").asInt()).isEqualTo(10300);
                ws.awaitClose(5_000);
                if (ws.closeCode() == 4429) {
                    closedAt = attempt;
                } else {
                    assertThat(ws.closeCode()).isEqualTo(4401);
                }
            }
        }
        assertThat(closedAt == null ? -1 : closedAt).as("第 %s 次失败起以 4429 关闭").isEqualTo(limit + 1);
    }

    // ================================================================== 请求帧：与 HTTP 等价

    @Test
    void requestFramesGetExactlyTheRepliesHttpPushWouldGive() throws Exception {
        String account = ACC_PREFIX + "wsq_" + uid();
        Client client = client();
        String admin = admin();
        try (WsClient ws = open(admin)) {
            // 查询（成功）、路径参数非法（失败 + 文案）、缺字段（10101）、校验失败（10100 + error[]）、成功无返回值
            List<String> cases = List.of(
                    "{\"account\":\"" + client.account() + "\"}",             // account.get 成功
                    "{\"account\":\"" + account + "\"}",                       // account.get 不存在
                    "{}",                                                       // account.get 缺字段
                    "{\"task_id\":\"abc\"}",                                    // task.cancel 非数字
                    "{}");                                                      // account.create 校验失败
            List<String> types = List.of("account.get", "account.get", "account.get", "task.cancel", "account.create");
            for (int i = 0; i < cases.size(); i++) {
                ObjectNode overWs = msg(types.get(i), cases.get(i));
                ws.send(overWs);
                JsonNode wsReply = ws.nextJson(5_000);
                assertThat(wsReply.path("reply_to").asText()).isEqualTo(overWs.get("mid").asText());
                assertThat(wsReply.path("type").asText()).isEqualTo(types.get(i));
                JsonNode httpReply = pushOne(bearer(admin), types.get(i), cases.get(i));
                assertThat(stable(wsReply)).as("%s %s：WS 与 HTTP 回执逐字段相同", types.get(i), cases.get(i))
                        .isEqualTo(stable(httpReply));
                // 每条请求恰好一条回执：此刻收件箱里没有多余帧
                assertThat(ws.peek(300)).as("不得多发帧").isNull();
            }
            // 失败回执的 data 为 null；成功无返回值的写操作回 {}
            ws.send(msg("task.cancel", "{\"task_id\":\"abc\"}"));
            assertThat(ws.nextJson(5_000).path("data").isNull()).isTrue();
            ws.send(msg("reg_code.issue", "{\"label\":\"msgit_ws_" + uid() + "\"}"));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isZero();

            // 幂等与 HTTP 同一套：同一主体同一 mid，换传输通道也是回放
            ObjectNode issue = msg("reg_code.issue", "{\"label\":\"msgit_ws_idem\"}");
            JsonNode overHttp = pushOne(bearer(admin), issue);
            ObjectNode sameMid = msgMid(issue.get("mid").asText(), "reg_code.issue", "{\"label\":\"msgit_ws_idem\"}");
            ws.send(sameMid);
            JsonNode replayed = ws.nextJson(5_000);
            assertThat(replayed.path("code").asInt()).isZero();
            assertThat(replayed.path("mid").asText()).isNotEqualTo(overHttp.path("mid").asText());
            assertThat(replayed.path("data")).as("业务字段回放首次回执").isEqualTo(overHttp.path("data"));
            ws.send(msgMid(issue.get("mid").asText(), "reg_code.issue", "{\"label\":\"msgit_ws_other\"}"));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isEqualTo(10501);

            // 主体无权的类型：只拒这一条，连接不断
            ws.send(msg("heartbeat.report", "{\"account\":\"" + client.account() + "\",\"hostname\":\"x\"}"));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isEqualTo(10300);
            ws.send(msg("status.get", null));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isZero();
        }
        // client / consumer 会话同理
        try (WsClient ws = open(client.accessToken())) {
            ws.send(msg("status.get", null));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isEqualTo(10300);
            ws.send(msg("heartbeat.report", "{\"account\":\"" + client.account() + "\",\"hostname\":\"ws\"}"));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isZero();
        }
    }

    // ================================================================== pull 帧

    @Test
    void pullFramesDeliverTheSameBatchesAsHttpPull() throws Exception {
        Client client = client();
        String admin = bearer(admin());
        String taskA = pushData(admin, "task.create", taskBody(client, "a")).path("task_id").asText();
        JsonNode overHttp = pullMessages(client.bearer(), "{\"stream\":\"task\",\"limit\":5}").get(0);
        assertThat(overHttp.path("data").path("task_id").asText()).isEqualTo(taskA);
        String taskB = pushData(admin, "task.create", taskBody(client, "b")).path("task_id").asText();

        try (WsClient ws = open(client.accessToken())) {
            String mid = "ws-" + uid() + uid();
            ws.send(frame(mid, "pull", obj("stream", "task", "limit", 5)));
            JsonNode reply = ws.nextJson(5_000);
            assertThat(reply.path("type").asText()).isEqualTo("pull");
            assertThat(reply.path("reply_to").asText()).isEqualTo(mid);
            assertThat(reply.path("code").asInt()).isZero();
            assertThat(fieldNames(reply.path("data")))
                    .containsExactlyInAnyOrder("stream", "has_more", "next_cursor", "server_time", "messages");
            JsonNode overWs = reply.path("data").path("messages").get(0);
            assertThat(overWs.path("data").path("task_id").asText()).isEqualTo(taskB);
            // 下发消息的形态与 HTTP 完全一致（除了 id / 时间这些每条都不同的值）
            assertThat(fieldNames(overWs)).isEqualTo(fieldNames(overHttp));
            assertThat(fieldNames(overWs.path("data"))).isEqualTo(fieldNames(overHttp.path("data")));
            assertThat(overWs.path("type").asText()).isEqualTo("task.dispatch");
            assertThat(overWs.has("reply_to")).isFalse();
            assertThat(overWs.path("data").path("task_type").asText()).isEqualTo("PROBE");
            assertThat(overWs.path("data").path("payload").isObject()).isTrue();

            // 空流立即返回空批；超时返回空批
            ws.send(frame("ws-" + uid() + uid(), "pull", obj("stream", "task", "wait_ms", 300)));
            JsonNode empty = ws.nextJson(5_000);
            assertThat(empty.path("code").asInt()).isZero();
            assertThat(empty.path("data").path("messages")).isEmpty();
            assertThat(empty.path("data").path("has_more").asBoolean()).isFalse();

            // 参数错误 / 无权的流：按回执返回，码同 HTTP
            ws.send(frame("ws-" + uid() + uid(), "pull", obj("stream", "inbox")));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isEqualTo(10102);
            ws.send(frame("ws-" + uid() + uid(), "pull", obj("stream", "delivery")));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isEqualTo(10300);
            // WebSocket 的 wait_ms 上限是 300 秒（HTTP 是 30 秒）
            ws.send(frame("ws-" + uid() + uid(), "pull", obj("stream", "task", "wait_ms", 300001)));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isEqualTo(10102);
            // 60 秒的等待在 WebSocket 上合法（HTTP 上限 30 秒）；待决期间再发一条同流的 pull → 10402；
            // 然后制造一个任务把挂起的那条唤醒
            String pendingMid = "ws-" + uid() + uid();
            ws.send(frame(pendingMid, "pull", obj("stream", "task", "wait_ms", 60000)));
            await(() -> true, 150);
            String dup = "ws-" + uid() + uid();
            ws.send(frame(dup, "pull", obj("stream", "task", "wait_ms", 100)));
            JsonNode conflict = ws.nextJson(5_000);
            assertThat(conflict.path("reply_to").asText()).isEqualTo(dup);
            assertThat(conflict.path("code").asInt()).isEqualTo(10402);
            String taskC = pushData(admin, "task.create", taskBody(client, "c")).path("task_id").asText();
            JsonNode woken = ws.nextJson(5_000);
            assertThat(woken.path("reply_to").asText()).isEqualTo(pendingMid);
            assertThat(woken.path("code").asInt()).isZero();
            assertThat(woken.path("data").path("messages").get(0).path("data").path("task_id").asText()).isEqualTo(taskC);
            // 挂起的那条已结案，现在可以再拉
            ws.send(frame("ws-" + uid() + uid(), "pull", obj("stream", "task", "wait_ms", 100)));
            assertThat(ws.nextJson(5_000).path("data").path("messages")).isEmpty();
        }
    }

    @Test
    void aPendingEventPullIsDeliveredTheMomentAnEventArrives() throws Exception {
        String admin = admin();
        Client client = client();
        try (WsClient ws = open(admin)) {
            // 先拿到当前末尾游标（这条立即返回）
            String boot = "ws-" + uid() + uid();
            ws.send(frame(boot, "pull", obj("stream", "event", "wait_ms", 0)));
            JsonNode bootReply = ws.nextJson(5_000);
            assertThat(bootReply.path("code").asInt()).isZero();
            String cursor = bootReply.path("data").path("next_cursor").asText();
            assertThat(cursor).isNotBlank();

            // 再挂一条长轮询（WebSocket 上限 300 秒）
            String pending = "ws-" + uid() + uid();
            ws.send(frame(pending, "pull", obj("stream", "event", "cursor", cursor, "wait_ms", 300000, "filter",
                    raw("{\"types\":[\"task.changed\"]}"))));
            await(() -> true, 150);

            long started = System.nanoTime();
            pushData(bearer(admin), "task.create", taskBody(client, "live"));

            JsonNode reply = ws.nextJson(5_000);
            assertThat(reply.path("reply_to").asText()).isEqualTo(pending);
            assertThat(reply.path("code").asInt()).isZero();
            assertThat(reply.path("data").path("messages").get(0).path("type").asText()).isEqualTo("task.changed");
            assertThat(reply.path("data").path("messages").get(0).path("seq").asText()).isNotBlank();
            assertThat((System.nanoTime() - started) / 1_000_000).as("事件到达即送达").isLessThan(4000);
            // 下一条接着用新游标读，不重复
            String next = reply.path("data").path("next_cursor").asText();
            assertThat(decode(next)).isGreaterThan(decode(cursor));
            ws.send(frame("ws-" + uid() + uid(), "pull", obj("stream", "event", "cursor", next, "wait_ms", 100)));
            assertThat(ws.nextJson(5_000).path("data").path("messages")).isEmpty();
        }
    }

    // ================================================================== 会话生命周期

    @Test
    void sessionsPerSubjectAreCappedAndContinuationChecksTheSubject() throws Exception {
        String admin = admin();
        int max = properties.getWs().getMaxSessionsPerSubject();
        assertThat(max).isGreaterThanOrEqualTo(2);
        List<WsClient> sessions = new ArrayList<>();
        try {
            for (int i = 0; i < max; i++) {
                sessions.add(open(admin));
            }
            try (WsClient extra = connect(null)) {
                String mid = "ws-" + uid() + uid();
                extra.send(frame(mid, "session.open", obj("token", admin)));
                JsonNode reply = extra.nextJson(5_000);
                assertThat(reply.path("code").asInt()).as("第 %s 条：超限", max + 1).isEqualTo(4409);
                assertThat(reply.path("message").asText()).contains("并发会话超限");
                extra.awaitClose(5_000);
                assertThat(extra.closeCode()).isEqualTo(4409);
            }
            // 已建立的会话不受影响
            sessions.get(0).send(msg("status.get", null));
            assertThat(sessions.get(0).nextJson(5_000).path("code").asInt()).isZero();

            // 续接：主体必须与原会话相同
            String other = admin();                       // 另一个 admin：不同主体
            String otherMid = "ws-" + uid() + uid();
            sessions.get(0).send(frame(otherMid, "session.open", obj("token", other)));
            JsonNode refused = sessions.get(0).nextJson(5_000);
            assertThat(refused.path("reply_to").asText()).isEqualTo(otherMid);
            assertThat(refused.path("code").asInt()).isEqualTo(10300);
            sessions.get(0).send(msg("status.get", null));
            assertThat(sessions.get(0).nextJson(5_000).path("code").asInt()).as("原会话不受影响").isZero();

            // 同一主体的新令牌：续接成功，之后用的是新令牌
            sessions.get(0).send(frame("ws-" + uid() + uid(), "session.open", obj("token", admin)));
            assertThat(sessions.get(0).nextJson(5_000).path("code").asInt()).isZero();
        } finally {
            for (WsClient session : sessions) {
                session.close();
            }
        }
        await(() -> handler().connectionCount() <= 1, 5000);
        // 名额归还后可以再建
        try (WsClient again = open(admin)) {
            assertThat(again.sessionOpenReply().path("code").asInt()).isZero();
        }
    }

    @Test
    void revokingTheCredentialClosesTheSessionAndContinuingWithTheNewTokenKeepsIt() throws Exception {
        Client client = client();
        String admin = bearer(admin());

        // 场景一：令牌被轮换掉（旧令牌失效），会话没有续接 → 续期时 4401
        try (WsClient stale = open(client.accessToken())) {
            pushData(admin, "token.issue", "{\"account\":\"" + client.account() + "\"}");
            long started = System.nanoTime();
            stale.awaitClose(8_000);
            assertThat(stale.closeCode()).as("凭据失效 → 4401").isEqualTo(4401);
            assertThat((System.nanoTime() - started) / 1_000_000).as("在一个续期周期内发现").isLessThan(7000);
        }

        // 场景二：轮换后用新令牌续接（同一条连接上再发一次 session.open）→ 会话一直可用。
        // 续接与「凭据复验」之间有一个几毫秒宽的竞态窗口：复验每 1000 ms 一次，恰好落在「令牌已轮换、
        // 续接帧还没被处理」之间时，会话会先被 4401 关掉（那正是场景一的行为）。碰上就换个账号重来。
        boolean kept = false;
        for (int attempt = 1; attempt <= 3 && !kept; attempt++) {
            kept = reopeningRightAfterRotationKeepsTheSession(admin, attempt == 3);
        }
        assertThat(kept).as("轮换后用新令牌续接，会话一直可用").isTrue();
    }

    /**
     * 场景二的一轮。续接赶在复验之前 → 验证会话跨过两个复验周期仍在、业务照常，返回 true；
     * 复验先到（续接帧还没被处理，会话就被 4401 关掉）→ 返回 false，由调用方重来。
     * 其它任何失败（不是 4401、或者已经是最后一次尝试）原样抛出，不吞。
     */
    private boolean reopeningRightAfterRotationKeepsTheSession(String admin, boolean lastAttempt) throws Exception {
        Client steady = client();
        try (WsClient ws = open(steady.accessToken())) {
            String fresh = pushData(admin, "token.issue", "{\"account\":\"" + steady.account() + "\"}")
                    .path("access_token").asText();
            try {
                ws.send(frame("ws-" + uid() + uid(), "session.open", obj("token", fresh)));
            } catch (java.util.concurrent.CompletionException e) {
                await(() -> ws.closeCode() == 4401, 3_000);
                if (lastAttempt || ws.closeCode() != 4401) {
                    throw e;
                }
                return false;
            }
            JsonNode reopened = ws.nextJsonIfOpen(5_000);
            if (reopened == null) {
                if (lastAttempt || ws.closeCode() != 4401) {
                    fail("续接之前连接就被关闭: " + ws.closeCode() + " " + ws.closeReason());
                }
                return false;
            }
            assertThat(reopened.path("code").asInt()).isZero();
            await(() -> false, 2600);                    // 越过至少两个续期周期
            assertThat(ws.closeCode()).as("会话仍在").isEqualTo(-1);
            ws.send(msg("heartbeat.report", "{\"account\":\"" + steady.account() + "\",\"hostname\":\"ws\"}"));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isZero();
            return true;
        }
    }

    @Test
    void serverPingsTheConnectionAndAClosedConnectionReleasesItsSlot() throws Exception {
        String admin = admin();
        try (WsClient ws = open(admin)) {
            assertThat(await(() -> ws.pings() >= 2, 6_000)).as("按 heartbeat-interval-ms 发 Ping").isTrue();
            assertThat(ws.closeCode()).as("客户端自动回 Pong：连接保持").isEqualTo(-1);
        }
        await(() -> handler().connectionCount() == 0, 5_000);
    }

    // ================================================================== 二进制 blob 通道

    @Test
    void blobBytesTravelAsBinaryFrames() throws Exception {
        Client client = client();
        byte[] content = new byte[700_000];                    // 超过一个分片（256 KiB）
        new SecureRandom().nextBytes(content);
        String sha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
        try {
            try (WsClient ws = open(client.accessToken())) {
                // blob.put 不带 content_base64：挂起，等下一帧二进制
                ObjectNode put = msg("blob.put", "{\"sha256\":\"" + sha + "\",\"size\":" + content.length + "}");
                ws.send(put);
                assertThat(ws.peek(400)).as("二进制帧到达前不回执").isNull();
                ws.socket().sendBinary(ByteBuffer.wrap(content), true).join();
                JsonNode stored = ws.nextJson(8_000);
                assertThat(stored.path("reply_to").asText()).isEqualTo(put.get("mid").asText());
                assertThat(stored.path("code").asInt()).isZero();
                assertThat(stored.path("data").path("status").asText()).isEqualTo("stored");
                assertThat(stored.path("data").path("size").asText()).isEqualTo(String.valueOf(content.length));
            }
            try (WsClient ws = open(admin())) {
                // blob.get binary=true：回执之后紧随二进制帧（分片），拼起来就是原字节
                ObjectNode get = msg("blob.get", "{\"sha256\":\"" + sha + "\",\"binary\":true}");
                ws.send(get);
                JsonNode reply = ws.nextJson(8_000);
                assertThat(reply.path("code").asInt()).isZero();
                assertThat(reply.path("data").has("content_base64")).as("binary=true 时不内联").isFalse();
                byte[] received = ws.nextBinary(8_000);
                assertThat(received).isEqualTo(content);

                // 超过二进制通道上限的 blob：这条请求只回一条拒绝回执（10505），不先发成功回执，也不发二进制
                byte[] big = new byte[(int) properties.getWs().getMaxBinaryBlobBytes() + 1];
                String bigSha = java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(big));
                String uploaded = pushData(client.bearer(), "blob.put", "{\"sha256\":\"" + bigSha + "\",\"size\":" + big.length
                        + ",\"content_base64\":\"" + java.util.Base64.getEncoder().encodeToString(big) + "\"}")
                        .path("status").asText();
                assertThat(uploaded).isNotBlank();
                ObjectNode bigGet = msg("blob.get", "{\"sha256\":\"" + bigSha + "\",\"binary\":true}");
                ws.send(bigGet);
                JsonNode tooBig = ws.nextJson(8_000);
                assertThat(tooBig.path("reply_to").asText()).isEqualTo(bigGet.get("mid").asText());
                assertThat(tooBig.path("type").asText()).isEqualTo("blob.get");
                assertThat(tooBig.path("code").asInt()).isEqualTo(10505);
                assertThat(tooBig.path("data").isNull()).isTrue();
                assertThat(ws.peek(600)).as("不发二进制帧，也没有第二条回执").isNull();
                purgeBlob(bigSha);

                // 没有挂起的 blob.put 却来了二进制帧 → 协议错误
                ws.socket().sendBinary(ByteBuffer.wrap(new byte[]{1, 2, 3}), true).join();
                ws.awaitClose(5_000);
                assertThat(ws.closeCode()).isEqualTo(1003);
            }
            // 挂起的 blob.put 被别的文本帧打断：那条以 10101 结案，别的帧照常处理
            try (WsClient ws = open(client.accessToken())) {
                ObjectNode abandoned = msg("blob.put", "{\"sha256\":\"" + sha + "\"}");
                ws.send(abandoned);
                ObjectNode status = msg("heartbeat.report", "{\"account\":\"" + client.account() + "\",\"hostname\":\"ws\"}");
                ws.send(status);
                JsonNode first = ws.nextJson(5_000);
                assertThat(first.path("reply_to").asText()).isEqualTo(abandoned.get("mid").asText());
                assertThat(first.path("code").asInt()).isEqualTo(10101);
                JsonNode second = ws.nextJson(5_000);
                assertThat(second.path("reply_to").asText()).isEqualTo(status.get("mid").asText());
                assertThat(second.path("code").asInt()).isZero();
            }
        } finally {
            purgeBlob(sha);
        }
    }

    // ================================================================== 协议错误与连接级限制

    @Test
    void protocolErrorsAreAnsweredWithoutDroppingTheSession() throws Exception {
        try (WsClient ws = open(admin())) {
            ws.socket().sendText("not json", true).join();
            JsonNode invalid = ws.nextJson(5_000);
            assertThat(invalid.path("type").asText()).isEqualTo("invalid");
            assertThat(invalid.path("code").asInt()).isEqualTo(10103);
            assertThat(invalid.path("data").isNull()).isTrue();
            ws.socket().sendText("[1,2,3]", true).join();
            assertThat(ws.nextJson(5_000).path("code").asInt()).isEqualTo(10103);
            ws.socket().sendText("42", true).join();
            assertThat(ws.nextJson(5_000).path("code").asInt()).isEqualTo(10103);

            // 信封字段错误：逐条回执
            ws.send(msgMid("short", "status.get", null));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isEqualTo(10102);
            ws.send(msgMid("ws-" + uid() + uid(), "no_such.type", null));
            assertThat(ws.nextJson(5_000).path("code").asInt()).isEqualTo(10102);
            ws.send(msg("status.get", null));
            assertThat(ws.nextJson(5_000).path("code").asInt()).as("会话照常可用").isZero();
        }
    }

    @Test
    void oversizedFramesAndFrameFloodsCloseTheConnection() throws Exception {
        int maxFrame = properties.getWs().getMaxFrameBytes();
        try (WsClient ws = open(admin())) {
            char[] filler = new char[maxFrame + 16];
            java.util.Arrays.fill(filler, ' ');
            ws.socket().sendText("{" + new String(filler) + "}", true).join();
            ws.awaitClose(10_000);
            assertThat(ws.closeCode()).as("超过 max_frame_bytes：容器以 1009 Message Too Big 关闭").isEqualTo(1009);
        }
        int budget = properties.getWs().getMaxFramesPerMinute();
        try (WsClient ws = open(admin())) {
            for (int i = 0; i < budget + 5 && ws.closeCode() < 0; i++) {
                try {
                    ws.socket().sendText("{}", true).join();
                } catch (RuntimeException e) {
                    break;                // 对端已经关闭
                }
            }
            ws.awaitClose(8_000);
            assertThat(ws.closeCode()).as("超过每分钟帧预算").isEqualTo(4429);
        }
    }

    // ================================================================== 客户端

    /** JDK WebSocket 的最小封装：收件箱里按序放文本帧（已解析）/ 二进制帧（已拼接）/ 关闭标记。 */
    final class WsClient implements java.net.http.WebSocket.Listener, AutoCloseable {

        private final BlockingQueue<Object> inbox = new LinkedBlockingQueue<>();
        private final StringBuilder text = new StringBuilder();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final AtomicInteger pings = new AtomicInteger();
        private volatile int closeCode = -1;
        private volatile String closeReason;
        private java.net.http.WebSocket socket;
        private JsonNode sessionOpenReply;

        /** 发送首帧 {@code session.open} 并返回它的回执；不是成功即判失败。 */
        JsonNode open(String token) throws Exception {
            send(frame("ws-" + uid() + uid(), "session.open", token == null ? null : obj("token", token)));
            JsonNode reply = nextJson(5_000);
            sessionOpenReply = reply;
            assertThat(reply.path("code").asInt()).as("session.open 回执: %s", reply).isZero();
            return reply;
        }

        JsonNode sessionOpenReply() {
            return sessionOpenReply;
        }

        @Override
        public CompletionStage<?> onText(java.net.http.WebSocket webSocket, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                inbox.add(text.toString());
                text.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(java.net.http.WebSocket webSocket, ByteBuffer data, boolean last) {
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            bytes.writeBytes(chunk);
            if (last) {
                inbox.add(bytes.toByteArray());
                bytes.reset();
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPing(java.net.http.WebSocket webSocket, ByteBuffer message) {
            pings.incrementAndGet();
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(java.net.http.WebSocket webSocket, int statusCode, String reason) {
            closeCode = statusCode;
            closeReason = reason;
            inbox.add(CLOSED);
            return null;
        }

        @Override
        public void onError(java.net.http.WebSocket webSocket, Throwable error) {
            inbox.add(error);
        }

        java.net.http.WebSocket socket() {
            return socket;
        }

        int pings() {
            return pings.get();
        }

        int closeCode() {
            return closeCode;
        }

        String closeReason() {
            return closeReason;
        }

        void send(JsonNode frame) {
            socket.sendText(frame.toString(), true).join();
        }

        /** 下一条文本帧（已解析）；等到的是关闭 / 错误 / 超时则直接判失败。 */
        JsonNode nextJson(long timeoutMs) throws Exception {
            Object item = inbox.poll(timeoutMs, TimeUnit.MILLISECONDS);
            if (item == null) {
                fail("等待文本帧超时（" + timeoutMs + " ms）");
            }
            if (item == CLOSED) {
                fail("连接已关闭: " + closeCode + " " + closeReason + "（本应收到文本帧）");
            }
            if (item instanceof Throwable error) {
                fail("连接出错: " + error);
            }
            if (item instanceof byte[] binary) {
                fail("收到二进制帧（" + binary.length + " 字节），本应是文本帧");
            }
            return objectMapper.readTree((String) item);
        }

        /**
         * 下一条文本帧；等到的是<b>关闭</b>时返回 null（只用在「允许连接此刻被关」的场景里，由调用方看关闭码）；
         * 错误 / 超时 / 二进制帧照旧直接判失败。
         */
        JsonNode nextJsonIfOpen(long timeoutMs) throws Exception {
            Object item = inbox.poll(timeoutMs, TimeUnit.MILLISECONDS);
            if (item == null) {
                fail("等待文本帧超时（" + timeoutMs + " ms）");
            }
            if (item == CLOSED) {
                return null;
            }
            if (item instanceof Throwable error) {
                fail("连接出错: " + error);
            }
            if (item instanceof byte[] binary) {
                fail("收到二进制帧（" + binary.length + " 字节），本应是文本帧");
            }
            return objectMapper.readTree((String) item);
        }

        /** 下一条完整二进制消息。 */
        byte[] nextBinary(long timeoutMs) throws Exception {
            Object item = inbox.poll(timeoutMs, TimeUnit.MILLISECONDS);
            if (item instanceof byte[] binary) {
                return binary;
            }
            return fail("等待二进制帧失败: " + item + "（关闭码 " + closeCode + "）");
        }

        /** 短暂窥视是否已有帧到达（没有则 null）。 */
        JsonNode peek(long timeoutMs) throws Exception {
            Object item = inbox.poll(timeoutMs, TimeUnit.MILLISECONDS);
            if (item == null) {
                return null;
            }
            if (item instanceof String json) {
                return objectMapper.readTree(json);
            }
            return fail("收到非文本帧: " + item);
        }

        /**
         * 等到关闭标记。关闭之前积压的回执帧（例如帧洪水的每条 10101）直接略过；
         * 超时、或连接以错误而不是关闭码收场，才算失败。
         */
        void awaitClose(long timeoutMs) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (true) {
                Object item = inbox.poll(Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (item == null) {
                    fail("连接没有在 " + timeoutMs + " ms 内关闭");
                }
                if (item == CLOSED) {
                    return;
                }
                if (item instanceof Throwable error) {
                    fail("连接出错而不是关闭: " + error);
                }
            }
        }

        @Override
        public void close() {
            opened.remove(this);
            if (closeCode < 0) {
                socket.sendClose(java.net.http.WebSocket.NORMAL_CLOSURE, "bye").join();
                try {
                    awaitClose(3_000);
                } catch (Exception ignored) {
                    // 对端已经先关了
                }
            }
            socket.abort();
        }
    }

    /** 建连（未鉴权）。{@code forwardedFor} 非空时带 X-Forwarded-For（限流按它算）。 */
    private WsClient connect(String forwardedFor) throws Exception {
        java.net.http.WebSocket.Builder builder = http.newWebSocketBuilder().subprotocols("wxsync.v1");
        if (forwardedFor != null) {
            builder.header("X-Forwarded-For", forwardedFor);
        }
        WsClient client = new WsClient();
        client.socket = builder.buildAsync(URI.create("ws://127.0.0.1:" + port + "/v1/ws"), client)
                .get(10, TimeUnit.SECONDS);
        opened.add(client);
        return client;
    }

    /** 建连并完成首帧鉴权，返回会话。 */
    private WsClient open(String token) throws Exception {
        WsClient client = connect(null);
        try {
            client.sessionOpenReply = client.open(token);
            return client;
        } catch (RuntimeException e) {
            client.close();
            throw e;
        }
    }

    // ================================================================== 助手

    @Autowired
    MessageWebSocketHandler wsHandler;

    private MessageWebSocketHandler handler() {
        return wsHandler;
    }

    private static ObjectNode obj(Object... kv) {
        ObjectNode node = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        for (int i = 0; i < kv.length; i += 2) {
            Object value = kv[i + 1];
            if (value instanceof Raw rawValue) {
                node.set((String) kv[i], read(rawValue.json()));
            } else if (value instanceof Integer n) {
                node.put((String) kv[i], n);
            } else if (value instanceof Boolean b) {
                node.put((String) kv[i], b);
            } else {
                node.put((String) kv[i], String.valueOf(value));
            }
        }
        return node;
    }

    private record Raw(String json) {
    }

    private static Raw raw(String json) {
        return new Raw(json);
    }

    private static JsonNode read(String json) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 一帧请求 / 通道级消息（信封字段齐全）。 */
    private ObjectNode frame(String mid, String type, ObjectNode data) {
        ObjectNode frame = objectMapper.createObjectNode();
        frame.put("v", 1);
        frame.put("mid", mid);
        frame.put("type", type);
        frame.put("ts", String.valueOf(System.currentTimeMillis()));
        if (data != null) {
            frame.set("data", data);
        }
        return frame;
    }

    private String taskBody(Client client, String suffix) {
        return "{\"task_type\":\"PROBE\",\"account\":\"" + client.account() + "\",\"target\":\""
                + NAME_PREFIX + "wstask_" + suffix + "_" + uid() + "\"}";
    }

    /** 去掉「每条响应都不同」的字段：回执自身的 mid / ts / trace_id、请求的 reply_to。 */
    private static JsonNode stable(JsonNode reply) {
        ObjectNode copy = reply.deepCopy();
        copy.remove(List.of("mid", "ts", "trace_id", "reply_to"));
        return copy;
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new TreeSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static long decode(String cursor) {
        return Long.parseLong(new String(java.util.Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8));
    }

    /** 轮询等待条件成立（上限 timeoutMs）。 */
    private static boolean await(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
            Thread.sleep(20);
        }
        return true;
    }

    /** blob 是内容寻址的落盘数据：测试结束即删行删文件。 */
    private void purgeBlob(String sha) throws Exception {
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement("DELETE FROM wx_blob WHERE sha256 = ?")) {
            statement.setString(1, sha);
            statement.executeUpdate();
        }
        java.nio.file.Files.deleteIfExists(java.nio.file.Path.of("data", "blobs", sha.substring(0, 2), sha.substring(2, 4), sha));
    }
}
