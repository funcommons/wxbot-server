package com.wechat.sync.server.msg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static com.wechat.sync.server.msg.MessageIntegrationSupport.SERVER_MID;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 推送 / 拉取两个 HTTP 入口（真库 + 真 Redis，MockMvc）：信封形态、批级与条级语义、
 * client / consumer / 匿名三类主体的完整链路。各类型回执的 data 形状与错误码由
 * {@code MessageAdminContractTest} 对着基线文件逐字段钉住（旧 REST 端点拆除前录下的那份）。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MessagePushIntegrationTest extends MessageIntegrationSupport {

    @BeforeAll
    @AfterAll
    void purgeTestData() throws Exception {
        purge();
    }

    // ================================================================== 信封与批级

    @Test
    void repliesEchoRequestTypeAndMidWithServerHeaderFields() {
        String admin = admin();
        ObjectNode status = msg("status.get", null);
        ObjectNode accounts = msg("account.list", "{\"page\":1,\"page_size\":5}");
        String trace = "0123456789abcdef0123456789abcdef";

        JsonNode envelope = push(bearer(admin), status, accounts);

        assertThat(envelope.path("code").asInt()).isZero();
        assertThat(envelope.path("message").asText()).isEqualTo("操作成功");
        assertThat(envelope.path("data").path("replies")).hasSize(2);
        assertThat(envelope.path("data").path("replies").get(0).path("reply_to").asText()).isEqualTo(status.get("mid").asText());
        assertThat(envelope.path("data").path("replies").get(1).path("reply_to").asText()).isEqualTo(accounts.get("mid").asText());

        for (JsonNode reply : envelope.path("data").path("replies")) {
            assertThat(reply.path("v").asInt()).isEqualTo(1);
            assertThat(reply.path("mid").asText()).matches(SERVER_MID);
            assertThat(reply.path("ts").asText()).matches("^[0-9]{13}$");
            assertThat(reply.path("code").asInt()).isZero();
            assertThat(reply.path("data").isObject()).isTrue();
            assertThat(reply.has("error")).as("成功回执省略 error").isFalse();
            assertThat(reply.has("seq")).as("seq 仅游标型流下发时出现").isFalse();
            Set<String> fields = new TreeSet<>();
            reply.fieldNames().forEachRemaining(fields::add);
            assertThat(fields).as("线上字段恰为信封定义的那些").containsExactlyInAnyOrder(
                    "v", "mid", "type", "ts", "data", "reply_to", "trace_id", "code", "message");
        }

        // 同一条 trace_id 贯穿整批
        String traceId = envelope.path("trace_id").asText();
        assertThat(traceId).isNotBlank();
        assertThat(envelope.path("data").path("replies")).allSatisfy(r ->
                assertThat(r.path("trace_id").asText()).isEqualTo(traceId));

        // X-Trace-Id 被采纳：本批所有回执与它相同
        MockHttpServletRequestBuilder request = MockMvcRequestBuilders.post("/v1/push").with(localIp()).header(HttpHeaders.AUTHORIZATION, bearer(admin))
                .header("X-Trace-Id", trace).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.createObjectNode().set("messages", batch(status, accounts)).toString());
        JsonNode traced = http(request);
        assertThat(traced.path("trace_id").asText()).isEqualTo(trace);
        assertThat(traced.path("data").path("replies")).allSatisfy(r ->
                assertThat(r.path("trace_id").asText()).isEqualTo(trace));
    }

    @Test
    void batchLevelRejectionsReturnTheSameCodeFamilyWithNullData() {
        String admin = bearer(admin());

        for (String body : List.of("{}", "{\"messages\":[]}", "{\"messages\":null}")) {
            JsonNode envelope = pushRaw(admin, body);
            assertThat(envelope.path("code").asInt()).as("缺 messages / 空数组 → 10101: %s", body).isEqualTo(10101);
            assertThat(envelope.path("data").isNull()).isTrue();
        }
        assertThat(pushRaw(admin, "{\"messages\":{}}").path("code").asInt()).as("messages 非数组").isEqualTo(10102);
        assertThat(pushRaw(admin, "not json").path("code").asInt()).as("JSON 无法解析").isEqualTo(10103);
        assertThat(pushRaw(admin, "").path("code").asInt()).as("空请求体").isEqualTo(10103);
        assertThat(pushRaw(admin, "[]").path("code").asInt()).as("请求体不是对象").isEqualTo(10103);

        ArrayNode tooMany = objectMapper.createArrayNode();
        for (int i = 0; i < 101; i++) {
            tooMany.add(msg("status.get", null));
        }
        assertThat(pushRaw(admin, objectMapper.createObjectNode().set("messages", tooMany).toString())
                .path("code").asInt()).as("超过 100 条").isEqualTo(10102);

        assertThat(pushRaw(admin, "{\"messages\":[{\"v\":2,\"mid\":\"m-000000001\",\"type\":\"status.get\",\"ts\":\"" + "1".repeat(13) + "\"}]}")
                .path("code").asInt()).as("不支持的信封版本").isEqualTo(10102);

        assertThat(push(null, msg("status.get", null)).path("code").asInt()).as("未带令牌而批次含 auth.register 之外的消息").isEqualTo(10200);
        assertThat(push("Bearer not.a.jwt", msg("status.get", null)).path("code").asInt()).as("令牌无效").isBetween(10200, 10299);
        assertThat(push(bearer(client().accessToken()), msg("status.get", null)).path("data").path("replies").get(0).path("code").asInt())
                .as("令牌有效但无权发该类型 → 只这一条 10300，不是整批拒绝").isEqualTo(10300);
    }

    @Test
    void partialFailureKeepsTheReplyArrayCompleteAndReports10700() {
        String admin = bearer(admin());
        ObjectNode unknown = msg("no_such.type", null);

        JsonNode envelope = push(admin, msg("status.get", null), unknown, msg("no_such.type2", null), msg("status.get", null));

        assertThat(envelope.path("code").asInt()).as("至少一条失败即 10700").isEqualTo(10700);
        JsonNode replies = envelope.path("data").path("replies");
        assertThat(replies).hasSize(4).as("回执数组与请求等长同序，失败不折叠");
        assertThat(replies.get(0).path("code").asInt()).isZero();
        assertThat(replies.get(1).path("code").asInt()).isEqualTo(10102);
        assertThat(replies.get(1).path("error").get(0).path("code").asText()).isEqualTo("UNKNOWN_TYPE");
        assertThat(replies.get(1).path("error").get(0).path("rejectedValue").asText()).isEqualTo("no_such.type");
        assertThat(replies.get(3).path("code").asInt()).isZero();

        JsonNode errors = envelope.path("error");
        assertThat(errors).hasSize(2);
        assertThat(errors.get(0).path("field").asText()).isEqualTo("messages[1]");
        assertThat(errors.get(0).path("rejectedValue").asText()).isEqualTo(unknown.get("mid").asText());
        assertThat(errors.get(1).path("field").asText()).isEqualTo("messages[2]");

        // 全部失败同样是 10700（ADR-3）：各条失败码可以不同
        JsonNode allFailed = push(admin, msg("no.such", null),
                msg("account.get", "{\"account\":\"" + ACC_PREFIX + "nobody\"}"));
        assertThat(allFailed.path("code").asInt()).isEqualTo(10700);
        assertThat(allFailed.path("data").path("replies").get(0).path("code").asInt()).isEqualTo(10102);
        assertThat(allFailed.path("data").path("replies").get(1).path("code").asInt()).isEqualTo(10400);
    }

    @Test
    void managementConsoleStaticTokenIsAcceptedOnBothEndpoints() {
        JsonNode replies = pushOk("Bearer wxbot-admin-2026", msg("status.get", null));
        assertThat(replies.get(0).path("code").asInt()).isZero();
        assertThat(pull("Bearer wxbot-admin-2026", "{\"stream\":\"event\",\"wait_ms\":0}").path("code").asInt()).isZero();
    }

    @Test
    void gzipEncodedPushIsDecompressedBeforeParsing() throws Exception {
        String admin = bearer(admin());
        byte[] gzip;
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream out = new java.util.zip.GZIPOutputStream(bytes)) {
            out.write(objectMapper.createObjectNode().set("messages", batch(msg("status.get", null))).toString()
                    .getBytes(StandardCharsets.UTF_8));
        }
        gzip = bytes.toByteArray();

        MockHttpServletRequestBuilder request = MockMvcRequestBuilders.post("/v1/push").with(localIp()).header(HttpHeaders.AUTHORIZATION, admin)
                .header(HttpHeaders.CONTENT_ENCODING, "gzip").contentType(MediaType.APPLICATION_JSON)
                .content(gzip);
        JsonNode envelope = http(request);

        assertThat(envelope.path("code").asInt()).isZero();
        assertThat(envelope.path("data").path("replies")).hasSize(1);
    }

    // ================================================================== 匿名与 client

    @Test
    void anonymousRegisterReturnsTheAccountAndItsTokenPair() {
        String admin = bearer(admin());
        String codeA = pushOne(admin, "reg_code.issue", "{\"label\":\"msgit_reg_a\"}").path("data").path("code").asText();
        String accountA = ACC_PREFIX + uid();
        String register = "{\"reg_code\":\"%s\",\"account\":\"%s\",\"wxid\":\"wxid_%s\",\"hostname\":\"host-msgit\","
                + "\"client_version\":\"1.2.0\"}";

        JsonNode reply = pushOne(null, "auth.register", register.formatted(codeA, accountA, uid()));

        assertThat(reply.path("code").asInt()).isZero();
        assertThat(fieldNames(reply.path("data")))
                .as("回执 = 账号 + 令牌对 + 硬上限").containsExactlyInAnyOrder(
                        "account", "access_token", "refresh_token", "expires_at");
        assertThat(reply.path("data").path("account").asText()).isEqualTo(accountA);
        assertThat(reply.path("data").path("access_token").asText()).isNotBlank();
        assertThat(reply.path("data").path("refresh_token").asText()).isNotBlank();
        assertThat(reply.path("data").path("expires_at").asText()).isNotBlank();

        // 注册得到的令牌可以直接继续推送：心跳 + 续期
        String access = reply.path("data").path("access_token").asText();
        assertThat(pushOne(bearer(access), "heartbeat.report", "{\"account\":\"" + accountA + "\",\"hostname\":\"host-msgit\"}")
                .path("code").asInt()).isZero();
        String refreshToken = reply.path("data").path("refresh_token").asText();
        JsonNode refreshEnvelope = push(bearer(refreshToken), msg("auth.refresh", "{\"refresh_token\":\"" + refreshToken + "\"}"));
        assertThat(refreshEnvelope.path("data").path("replies").isArray())
                .as("auth.refresh 整批: %s", refreshEnvelope)
                .isTrue();
        JsonNode refreshed = refreshEnvelope.path("data").path("replies").get(0);
        assertThat(refreshed.path("code").asInt()).as("auth.refresh 回执: %s", refreshEnvelope).isZero();
        assertThat(fieldNames(refreshed.path("data"))).containsExactlyInAnyOrder("access_token", "refresh_token", "expires_at");
        assertThat(refreshed.path("data").path("access_token").asText()).isNotBlank().isNotEqualTo(access);
        assertThat(refreshed.path("data").path("refresh_token").asText()).isNotBlank().isNotEqualTo(refreshToken);
        // 轮换后的新令牌对立刻可用；旧 access 令牌按框架语义处理（族内旧令牌是否立即失效不在本接口契约内）
        String newAccess = refreshed.path("data").path("access_token").asText();
        assertThat(pushOne(bearer(newAccess), "heartbeat.report", "{\"account\":\"" + accountA + "\",\"hostname\":\"host-msgit\"}")
                .path("code").asInt()).as("轮换后的 access 令牌").isZero();
        // access 令牌发不了 auth.refresh（只认 refresh 型别令牌）：只拒这一条
        assertThat(pushOne(bearer(newAccess), "auth.refresh", "{\"refresh_token\":\"x\"}").path("code").asInt()).isEqualTo(10300);
        // 旧 refresh 令牌已一次性消费：再用 → 102xx 整批拒绝（重用检测撤销整族）
        assertThat(pushOne(bearer(refreshToken), "auth.refresh", "{\"refresh_token\":\"" + refreshToken + "\"}")
                .path("code").asInt()).isBetween(10200, 10299);
    }

    @Test
    void heartbeatAndRelationReportsKeepTheirReplyShapes() {
        Client client = client();
        String heartbeat = "{\"account\":\"" + client.account() + "\",\"hostname\":\"DESKTOP-MSGIT\","
                + "\"client_version\":\"1.2.0\",\"wechat_version\":\"4.2.0.11\",\"db_size_bytes\":1024,\"logged_in\":true}";

        JsonNode heartbeatReply = pushOne(client.bearer(), "heartbeat.report", heartbeat);

        assertThat(heartbeatReply.path("code").asInt()).isZero();
        assertThat(fieldNames(heartbeatReply.path("data"))).as("心跳回执只有服务端时间").containsExactly("server_time");
        assertThat(heartbeatReply.path("data").path("server_time").asText()).isNotBlank();

        String relations = "{\"account\":\"" + client.account() + "\",\"contacts\":[],\"groups\":[],"
                + "\"group_members\":[],\"labels\":[],\"label_members\":[],\"conversations\":[]}";
        JsonNode relationsReply = pushOne(client.bearer(), "relation.report", relations);
        assertThat(relationsReply.path("code").asInt()).isZero();
        assertThat(fieldNames(relationsReply.path("data"))).as("关系上报回执 = 账号 + 各类 upsert 计数")
                .containsExactlyInAnyOrder("account", "upserted");
        assertThat(relationsReply.path("data").path("account").asText()).isEqualTo(client.account());
        JsonNode upserted = relationsReply.path("data").path("upserted");
        List<Integer> counts = new java.util.ArrayList<>();
        upserted.forEach(count -> counts.add(count.asInt()));
        assertThat(counts).as("空批上报：各类计数都是 0（%s）", upserted).isNotEmpty().containsOnly(0);

        // 上报载荷的 account 与令牌不一致 → 10300（与现状一致）
        assertThat(pushOne(client.bearer(), "heartbeat.report",
                "{\"account\":\"" + ACC_PREFIX + "someone_else\"}").path("code").asInt()).isEqualTo(10300);
    }

    @Test
    void messageReportKeepsIngestSemantics() {
        Client client = client();
        String chat = chat();
        long localId = System.currentTimeMillis() % 1_000_000_000L;
        String payload = report(client.account(), chat, localId, "hello via message api", System.currentTimeMillis() / 1000);

        JsonNode first = pushOne(client.bearer(), "message.report", payload);
        JsonNode reply = pushOne(client.bearer(), "message.report", payload);

        assertThat(first.path("code").asInt()).as("首次上报: %s", first).isZero();
        assertThat(reply.path("code").asInt()).isZero();
        assertThat(fieldNames(reply.path("data"))).as("回执 data 结构不随动作变化").isEqualTo(fieldNames(first.path("data")));
        JsonNode firstResult = first.path("data").path("results").get(0);
        JsonNode newResult = reply.path("data").path("results").get(0);
        assertThat(firstResult.path("action").asText()).isEqualTo("inserted");
        assertThat(newResult.path("action").asText()).as("同一载荷再报一次是幂等的：动作由 inserted 变 unchanged")
                .isEqualTo("unchanged");
        for (String field : List.of("shard", "local_id", "dedup_key", "message_id")) {
            assertThat(newResult.path(field)).as(field).isEqualTo(firstResult.path(field));
        }

        // 错误路径：整批无一条合法 → 10100，data=null，error[] 逐条点名失败字段
        String invalid = "{\"account\":\"" + client.account() + "\",\"chats\":[{\"chat_username\":\"" + chat + "\","
                + "\"messages\":[{\"shard\":\"db/MSG0.db\",\"local_id\":1,\"create_time_raw\":1,\"content_sha256\":\"zz\"}]}]}";
        JsonNode invalidReply = pushOne(client.bearer(), "message.report", invalid);
        assertThat(invalidReply.path("code").asInt()).isEqualTo(10100);
        assertThat(invalidReply.path("data").isNull()).isTrue();
        assertThat(invalidReply.path("error").isArray()).isTrue();
        assertThat(invalidReply.path("error").toString()).contains("content_sha256");

        // 部分失败：10700，data 与 error 并存——data 只含成功条目，结构与全成功时一致；error[] 列失败的那条
        JsonNode partialReply = pushOne(client.bearer(), "message.report",
                partialReport(client.account(), chat(), localId + 2, "p3", "p2"));
        assertThat(partialReply.path("code").asInt()).isEqualTo(10700);
        assertThat(fieldNames(partialReply.path("data")))
                .as("10700 部分成功：data 结构与全成功时相同").isEqualTo(fieldNames(first.path("data")));
        assertThat(partialReply.path("data").path("results")).hasSize(1);
        assertThat(partialReply.path("data").path("results").get(0).path("action").asText()).isEqualTo("inserted");
        assertThat(fieldNames(partialReply.path("data").path("results").get(0)))
                .isEqualTo(fieldNames(first.path("data").path("results").get(0)));
        assertThat(partialReply.path("error")).hasSize(1);

        // 消息查得到：admin 用 message.get 读回同一条
        String admin = bearer(admin());
        JsonNode detail = pushOne(admin, "message.get", "{\"message_id\":\"" + newResult.path("message_id").asText() + "\"}");
        assertThat(detail.path("code").asInt()).isZero();
        assertThat(detail.path("data").path("chat_username").asText()).isEqualTo(chat);
    }

    /** 一条合法 + 一条非法（local_id 为负）的消息批上报：错误里的具体值随种子变化，结构不变。 */
    private String partialReport(String account, String chat, long localId, String okSeed, String badSeed) {
        return "{\"account\":\"" + account + "\",\"chats\":["
                + "{\"chat_username\":\"" + chat + "\",\"messages\":[{\"shard\":\"db/MSG0.db\",\"local_id\":" + localId
                + ",\"create_time_raw\":1700000000,\"content_sha256\":\"" + sha256Of(okSeed) + "\",\"body\":\"ok\"}]},"
                + "{\"chat_username\":\"" + chat + "\",\"messages\":[{\"shard\":\"db/MSG0.db\",\"local_id\":-5,"
                + "\"create_time_raw\":1700000000,\"content_sha256\":\"" + sha256Of(badSeed) + "\"}]}]}";
    }

    // ================================================================== 任务链路

    @Test
    void taskLifecycleRunsEndToEndAcrossPushAndPull() {
        Client client = client();
        String admin = bearer(admin());
        String target = NAME_PREFIX + "task_" + uid();
        ObjectNode create = msg("task.create", "{\"task_type\":\"PROBE\",\"account\":\"" + client.account()
                + "\",\"target\":\"" + target + "\",\"payload\":{\"note\":\"via push\",\"nested\":[1,2]}}");

        JsonNode created = push(admin, create).path("data").path("replies").get(0);
        assertThat(created.path("code").asInt()).isZero();
        String taskId = created.path("data").path("task_id").asText();
        assertThat(taskId).matches("^[0-9]+$").as("ID 线上为字符串");
        assertThat(fieldNames(created.path("data"))).as("归一化 2：裸标量响应包成对象")
                .containsExactlyInAnyOrder("task_id");

        // 同 mid 同载荷：回放首次回执，不会建出第二个任务（同键活动任务已存在本应 10402）
        JsonNode replayed = push(admin, create).path("data").path("replies").get(0);
        assertThat(replayed.path("code").asInt()).isZero();
        assertThat(replayed.path("data").path("task_id").asText()).isEqualTo(taskId);

        // client 拉取即认领
        JsonNode dispatch = pull(client.bearer(), "{\"stream\":\"task\",\"limit\":1}");
        assertThat(dispatch.path("code").asInt()).isZero();
        assertThat(dispatch.path("data").path("stream").asText()).isEqualTo("task");
        JsonNode task = dispatch.path("data").path("messages").get(0);
        assertThat(task.path("type").asText()).isEqualTo("task.dispatch");
        assertThat(task.path("mid").asText()).matches(SERVER_MID);
        assertThat(task.has("reply_to")).isFalse();
        assertThat(task.path("data").path("task_id").asText()).isEqualTo(taskId);
        assertThat(task.path("data").path("task_type").asText()).isEqualTo("PROBE");
        assertThat(task.path("data").path("payload").path("note").asText()).as("payload 是 JSON 对象").isEqualTo("via push");
        assertThat(task.path("data").path("payload").path("nested").isArray()).isTrue();
        String leaseId = task.path("data").path("lease_id").asText();
        assertThat(leaseId).isNotBlank();
        assertThat(task.path("data").path("lease_until").asText()).contains("T");
        assertThat(task.path("data").path("attempts").asInt()).isEqualTo(1);
        assertThat(pull(client.bearer(), "{\"stream\":\"task\",\"limit\":1}").path("data").path("messages"))
                .as("已认领的任务不会被第二个拉取重复下发").isEmpty();

        // admin 列表里 payload 也是对象
        JsonNode row = rowsWhere(pushOne(admin, "task.list", "{\"account\":\"" + client.account() + "\",\"page_size\":100}")
                .path("data").path("list"), "id", taskId).get(0);
        assertThat(row.path("status").asText()).isEqualTo("DISPATCHED");
        assertThat(row.path("payload").path("note").asText()).isEqualTo("via push");

        // 续租
        JsonNode renewed = pushOne(client.bearer(), "task.renew",
                "{\"task_id\":\"" + taskId + "\",\"lease_id\":\"" + leaseId + "\"}");
        assertThat(renewed.path("code").asInt()).isZero();
        assertThat(renewed.path("data").path("task_status").asText()).isEqualTo("RUNNING");

        // 汇报成功：result 是对象
        JsonNode reported = pushOne(client.bearer(), "task.report", "{\"task_id\":\"" + taskId + "\",\"lease_id\":\"" + leaseId
                + "\",\"outcome\":\"succeeded\",\"result\":{\"ok\":true,\"items\":[1]}}");
        assertThat(reported.path("code").asInt()).isZero();
        assertThat(fieldNames(reported.path("data"))).containsExactlyInAnyOrder("replayed", "task_status", "result", "error");
        assertThat(reported.path("data").path("replayed").asBoolean()).isFalse();
        assertThat(reported.path("data").path("task_status").asText()).isEqualTo("SUCCEEDED");
        assertThat(reported.path("data").path("result").path("ok").asBoolean()).as("归一化 7：result 是对象").isTrue();
        assertThat(reported.path("data").path("error").isNull()).isTrue();

        // 同 lease 的终态重放：幂等成功
        JsonNode replayReport = pushOne(client.bearer(), "task.report", "{\"task_id\":\"" + taskId + "\",\"lease_id\":\"" + leaseId
                + "\",\"outcome\":\"succeeded\",\"result\":{\"ok\":true,\"items\":[1]}}");
        assertThat(replayReport.path("data").path("replayed").asBoolean()).isTrue();
        assertThat(replayReport.path("data").path("task_status").asText()).isEqualTo("SUCCEEDED");

        // 执行历史里 result 也是对象
        JsonNode run = pushOne(admin, "task_run.list", "{\"task_id\":\"" + taskId + "\"}").path("data").path("list").get(0);
        assertThat(run.path("outcome").asText()).isEqualTo("SUCCEEDED");
        assertThat(run.path("result").path("items").isArray()).isTrue();

        // 失败路径：已成功的任务不能取消、也不能重置（终态，10402）
        JsonNode cancelReply = pushOne(admin, "task.cancel", "{\"task_id\":\"" + taskId + "\"}");
        assertThat(cancelReply.path("code").asInt()).isEqualTo(10402);
        assertThat(cancelReply.path("data").isNull()).isTrue();
        assertThat(cancelReply.path("message").asText()).isNotBlank();
        assertThat(pushOne(admin, "task.reset", "{\"task_id\":\"" + taskId + "\"}").path("code").asInt()).isEqualTo(10402);
        assertThat(pushOne(admin, "task.cancel", "{\"task_id\":\"abc\"}").path("code").asInt()).isEqualTo(10102);
        assertThat(pushOne(admin, "task.cancel", "{}").path("code").asInt()).as("路径参数缺失").isEqualTo(10101);
        assertThat(pushOne(admin, "task.cancel", "{\"task_id\":\"abc\"}").path("code").asInt()).isEqualTo(10102);
        assertThat(pushOne(admin, "task.cancel", "{}").path("code").asInt()).as("路径参数缺失").isEqualTo(10101);

        // fail（不可重试）→ DEAD；异 lease 迟到回报 → 10603
        String target2 = NAME_PREFIX + "task_" + uid();
        String taskId2 = pushOne(admin, "task.create", "{\"task_type\":\"PROBE\",\"account\":\"" + client.account()
                + "\",\"target\":\"" + target2 + "\"}").path("data").path("task_id").asText();
        String lease2 = pull(client.bearer(), "{\"stream\":\"task\",\"limit\":1}").path("data").path("messages").get(0)
                .path("data").path("lease_id").asText();
        JsonNode failed = pushOne(client.bearer(), "task.report", "{\"task_id\":\"" + taskId2 + "\",\"lease_id\":\"" + lease2
                + "\",\"outcome\":\"failed\",\"error\":\"boom\",\"retryable\":false}");
        assertThat(failed.path("data").path("task_status").asText()).isEqualTo("DEAD");
        assertThat(failed.path("data").path("error").asText()).isEqualTo("boom");
        assertThat(pushOne(client.bearer(), "task.report", "{\"task_id\":\"" + taskId2 + "\",\"lease_id\":\"" + lease2
                + "\",\"outcome\":\"maybe\"}").path("code").asInt()).isEqualTo(10102);
        assertThat(pushOne(client.bearer(), "task.renew", "{\"task_id\":\"" + taskId2 + "\",\"lease_id\":\"not-the-lease\"}")
                .path("code").asInt()).isEqualTo(10603);
        assertThat(pushOne(client.bearer(), "task.renew", "{\"task_id\":\"" + taskId2 + "\"}").path("code").asInt())
                .as("缺 lease_id 走原 DTO 的校验").isEqualTo(10100);

        // 取消：无返回值的写操作回 data: {}
        String target3 = NAME_PREFIX + "task_" + uid();
        String taskId3 = pushOne(admin, "task.create", "{\"task_type\":\"PROBE\",\"account\":\"" + client.account()
                + "\",\"target\":\"" + target3 + "\"}").path("data").path("task_id").asText();
        JsonNode cancelled = pushOne(admin, "task.cancel", "{\"task_id\":\"" + taskId3 + "\"}");
        assertThat(cancelled.path("code").asInt()).isZero();
        assertThat(cancelled.path("data").isObject()).isTrue();
        assertThat(cancelled.path("data").isEmpty()).as("归一化 3：无返回值 → {}").isTrue();
        JsonNode reset = pushOne(admin, "task.reset", "{\"task_id\":\"" + taskId2 + "\"}");
        assertThat(reset.path("code").asInt()).as("DEAD 可重置").isZero();
    }

    @Test
    void taskReportAndRenewKeepResultAndReplaySemantics() throws Exception {
        Client client = client();
        String admin = bearer(admin());
        for (int i = 0; i < 2; i++) {
            pushOne(admin, "task.create", "{\"task_type\":\"PROBE\",\"account\":\"" + client.account()
                    + "\",\"target\":\"" + NAME_PREFIX + "parity_" + uid() + "\"}");
        }
        JsonNode first = pullMessages(client.bearer(), "{\"stream\":\"task\",\"limit\":2}");
        assertThat(first).hasSize(2);
        String idA = first.get(0).path("data").path("task_id").asText();
        String idB = first.get(1).path("data").path("task_id").asText();
        String leaseB = first.get(1).path("data").path("lease_id").asText();

        // 续租：DISPATCHED → RUNNING
        JsonNode renewed = pushOne(client.bearer(), "task.renew", "{\"task_id\":\"" + idB + "\",\"lease_id\":\"" + leaseB + "\"}");
        assertThat(renewed.path("code").asInt()).isZero();
        assertThat(renewed.path("data").path("task_status").asText()).isEqualTo("RUNNING");

        // result 也接受写成 JSON 字符串的旧客户端形态：生效，replayed=false
        JsonNode reported = pushOne(client.bearer(), "task.report", "{\"task_id\":\"" + idB + "\",\"lease_id\":\"" + leaseB
                + "\",\"outcome\":\"succeeded\",\"result\":\"{\\\"sent\\\":true}\"}");
        assertThat(reported.path("code").asInt()).isZero();
        assertThat(reported.path("data").path("replayed").asBoolean()).isFalse();
        assertThat(reported.path("data").path("task_status").asText()).isEqualTo("SUCCEEDED");

        // 同 lease 的终态重放：幂等成功；result 回的是库内 JSONB 的对象形态（与写进来时的字符串形态同一个值）
        JsonNode replayed = pushOne(client.bearer(), "task.report", "{\"task_id\":\"" + idB + "\",\"lease_id\":\"" + leaseB
                + "\",\"outcome\":\"succeeded\",\"result\":{\"sent\":true}}");
        assertThat(replayed.path("data").path("replayed").asBoolean()).as("同 lease 重放").isTrue();
        assertThat(replayed.path("data").path("task_status").asText()).isEqualTo("SUCCEEDED");
        assertThat(replayed.path("data").path("result")).as("result 是 JSON 对象")
                .isEqualTo(objectMapper.createObjectNode().set("sent", objectMapper.createObjectNode().booleanNode(true)));

        // 异 lease 迟到回报 → 10603（租约失效透传，不改码）
        JsonNode lost = pushOne(client.bearer(), "task.report",
                "{\"task_id\":\"" + idA + "\",\"lease_id\":\"stale\",\"outcome\":\"failed\"}");
        assertThat(lost.path("code").asInt()).isEqualTo(10603);
        assertThat(lost.path("data").isNull()).isTrue();
    }

    // ================================================================== consumer 链路

    @Test
    void deliveryLifecycleRunsEndToEndAcrossPullAndPush() {
        Client client = client();
        String admin = bearer(admin());
        ObjectNode createConsumer = msg("consumer.create",
                "{\"name\":\"" + NAME_PREFIX + "cons_" + uid() + "\",\"enable_poll\":true,\"enable_webhook\":false,\"remark\":\"消息化接口测试\"}");
        JsonNode consumer = pushOneRaw(admin, createConsumer);
        String consumerId = consumer.path("data").path("id").asText();
        String pollToken = consumer.path("data").path("poll_token").asText();
        assertThat(consumer.path("code").asInt()).isZero();
        assertThat(pollToken).startsWith("wxc_");
        assertThat(consumer.path("data").has("webhook_secret")).as("未启用 WEBHOOK 则没有密钥").isTrue();
        assertThat(consumer.path("data").path("webhook_secret").isNull()).isTrue();

        // 响应丢失后同 mid 重发可以取回同一把 poll_token（§7.2：一次性凭据因此可恢复）
        assertThat(pushOneRaw(admin, createConsumer).path("data").path("poll_token").asText()).isEqualTo(pollToken);

        String subName = NAME_PREFIX + "sub_" + uid();
        JsonNode subscription = pushOne(admin, "subscription.create", "{\"consumer_id\":\"" + consumerId + "\",\"name\":\"" + subName
                + "\",\"filter\":{},\"delivery_mode\":\"POLL\",\"order_mode\":\"PARALLEL\",\"visible_seconds\":60,"
                + "\"max_attempts\":5,\"backoff_base_seconds\":1}");
        assertThat(subscription.path("code").asInt()).isZero();
        String subscriptionId = subscription.path("data").path("subscription").path("id").asText();
        assertThat(subscription.path("data").path("already_exists").asBoolean()).isFalse();
        JsonNode again = pushOne(admin, "subscription.create", "{\"consumer_id\":\"" + consumerId + "\",\"name\":\"" + subName
                + "\",\"filter\":{},\"delivery_mode\":\"POLL\"}");
        assertThat(again.path("data").path("already_exists").asBoolean()).as("重复订阅幂等").isTrue();
        matcher.refresh();     // 入库钩子按内存快照匹配

        // 一条新消息 → 一条投递
        String chat = chat();
        long localId = System.currentTimeMillis() % 1_000_000_000L;
        JsonNode ingested = pushOne(client.bearer(), "message.report",
                report(client.account(), chat, localId, "hello consumer", System.currentTimeMillis() / 1000));
        assertThat(ingested.path("code").asInt()).isZero();
        String messageId = ingested.path("data").path("results").get(0).path("message_id").asText();

        JsonNode dispatch = pull(bearer(pollToken), "{\"stream\":\"delivery\",\"wait_ms\":0}");
        assertThat(dispatch.path("code").asInt()).isZero();
        JsonNode delivery = dispatch.path("data").path("messages").get(0);
        assertThat(delivery.path("type").asText()).isEqualTo("delivery.dispatch");
        assertThat(delivery.path("data").path("subscription_id").asText()).isEqualTo(subscriptionId);
        assertThat(delivery.path("data").path("message").path("id").asText()).isEqualTo(messageId);
        assertThat(delivery.path("data").path("message").path("body").asText()).isEqualTo("hello consumer");
        assertThat(delivery.path("data").path("attempt").asInt()).isEqualTo(1);
        String deliveryId = delivery.path("data").path("delivery_id").asText();
        String leaseId = delivery.path("data").path("lease_id").asText();
        assertThat(delivery.path("data").path("lease_until").asText()).isNotBlank();
        assertThat(pull(bearer(pollToken), "{\"stream\":\"delivery\",\"wait_ms\":0}").path("data").path("messages"))
                .as("在飞（未 ack）的投递不会被重复下发").isEmpty();

        // ack：逐条回执，不需要订阅 id
        JsonNode acked = pushOne(bearer(pollToken), "delivery.report",
                "{\"delivery_id\":\"" + deliveryId + "\",\"lease_id\":\"" + leaseId + "\",\"outcome\":\"ack\"}");
        assertThat(acked.path("code").asInt()).isZero();
        assertThat(fieldNames(acked.path("data"))).containsExactlyInAnyOrder("delivery_id", "replayed");
        assertThat(acked.path("data").path("delivery_id").asText()).isEqualTo(deliveryId);
        assertThat(acked.path("data").path("replayed").asBoolean()).isFalse();
        assertThat(pushOne(bearer(pollToken), "delivery.report",
                "{\"delivery_id\":\"" + deliveryId + "\",\"lease_id\":\"" + leaseId + "\",\"outcome\":\"ack\"}")
                .path("data").path("replayed").asBoolean()).as("同 lease 终态重放").isTrue();

        // 异 lease → 10606；不存在 → 10605；outcome 非法 → 10102
        JsonNode lost = pushOne(bearer(pollToken), "delivery.report",
                "{\"delivery_id\":\"" + deliveryId + "\",\"lease_id\":\"stale\",\"outcome\":\"nack\"}");
        assertThat(lost.path("code").asInt()).isEqualTo(10606);
        assertThat(pushOne(bearer(pollToken), "delivery.report",
                "{\"delivery_id\":\"999\",\"lease_id\":\"x\",\"outcome\":\"ack\"}").path("code").asInt()).isEqualTo(10605);
        assertThat(pushOne(bearer(pollToken), "delivery.report",
                "{\"delivery_id\":\"" + deliveryId + "\",\"lease_id\":\"" + leaseId + "\",\"outcome\":\"later\"}").path("code").asInt())
                .isEqualTo(10102);

        JsonNode row = rowsWhere(pushOne(admin, "delivery.list", "{\"subscription_id\":\"" + subscriptionId + "\"}")
                .path("data").path("list"), "id", deliveryId).get(0);
        assertThat(row.path("status").asText()).isEqualTo("DELIVERED");

        // 主体与流 / 类型的对应关系（§5.7）
        assertThat(pull(bearer(pollToken), "{\"stream\":\"task\"}").path("code").asInt()).as("consumer 拉不了 task").isEqualTo(10300);
        assertThat(pull(client.bearer(), "{\"stream\":\"delivery\"}").path("code").asInt()).as("client 拉不了 delivery").isEqualTo(10300);
        assertThat(pull(bearer(pollToken), "{\"stream\":\"event\"}").path("code").asInt()).as("consumer 拉不了 event").isEqualTo(10300);
        assertThat(pull(client.bearer(), "{\"stream\":\"event\"}").path("code").asInt()).as("client 拉不了 event").isEqualTo(10300);
        assertThat(pull(admin, "{\"stream\":\"task\"}").path("code").asInt()).as("admin 拉不了 task").isEqualTo(10300);
        assertThat(pull(admin, "{\"stream\":\"delivery\"}").path("code").asInt()).isEqualTo(10300);
        assertThat(pushOne(bearer(pollToken), "status.get", (String) null).path("code").asInt()).as("consumer 发不了管理类").isEqualTo(10300);
        assertThat(pushOne(client.bearer(), "delivery.report", "{\"delivery_id\":\"1\",\"lease_id\":\"x\",\"outcome\":\"ack\"}")
                .path("code").asInt()).as("client 发不了 delivery.report").isEqualTo(10300);
        assertThat(pushOne(admin, "blob.put", "{\"sha256\":\"" + "0".repeat(64) + "\"}").path("code").asInt())
                .as("admin 发不了上报类").isEqualTo(10300);
    }

    @Test
    void nackRetriesWithBackoffAndDeadLettersWhenAttemptsAreExhausted() throws Exception {
        Client client = client();
        String admin = bearer(admin());
        JsonNode consumer = pushData(admin, "consumer.create",
                "{\"name\":\"" + NAME_PREFIX + "nack_" + uid() + "\",\"enable_poll\":true,\"enable_webhook\":false}");
        String consumerId = consumer.path("id").asText();
        String pollToken = consumer.path("poll_token").asText();
        String subscriptionId = pushData(admin, "subscription.create", "{\"consumer_id\":\"" + consumerId + "\",\"name\":\""
                + NAME_PREFIX + "nacksub_" + uid() + "\",\"filter\":{},\"delivery_mode\":\"POLL\",\"max_attempts\":2,\"visible_seconds\":30}")
                .path("subscription").path("id").asText();
        matcher.refresh();
        pushData(client.bearer(), "message.report",
                report(client.account(), chat(), System.currentTimeMillis() % 1_000_000_000L, "retry me", System.currentTimeMillis() / 1000));

        JsonNode first = pullMessages(bearer(pollToken), "{\"stream\":\"delivery\",\"wait_ms\":0}").get(0);
        String deliveryId = first.path("data").path("delivery_id").asText();
        String lease1 = first.path("data").path("lease_id").asText();

        // 首 nack 立即重试：回 PENDING，可被再次拉到（attempt=2）
        JsonNode nack = pushData(bearer(pollToken), "delivery.report",
                "{\"delivery_id\":\"" + deliveryId + "\",\"lease_id\":\"" + lease1 + "\",\"outcome\":\"nack\"}");
        assertThat(nack.path("replayed").asBoolean()).isFalse();
        JsonNode second = pullMessages(bearer(pollToken), "{\"stream\":\"delivery\",\"wait_ms\":2000}").get(0);
        assertThat(second.path("data").path("delivery_id").asText()).isEqualTo(deliveryId);
        assertThat(second.path("data").path("attempt").asInt()).isEqualTo(2);
        String lease2 = second.path("data").path("lease_id").asText();

        // 额度用尽 → DEAD
        pushData(bearer(pollToken), "delivery.report",
                "{\"delivery_id\":\"" + deliveryId + "\",\"lease_id\":\"" + lease2 + "\",\"outcome\":\"nack\"}");
        assertThat(deliveryStatus(admin, subscriptionId, deliveryId)).isEqualTo("DEAD");

        // 救济：死信重排回 PENDING，随后被立即取到
        JsonNode requeued = pushData(admin, "delivery.requeue_dead", "{\"subscription_id\":\"" + subscriptionId + "\"}");
        assertThat(requeued.path("requeued").asInt()).isEqualTo(1);
        assertThat(requeued.path("requeued").isNumber()).as("Integer 保持数值").isTrue();
        JsonNode third = pullMessages(bearer(pollToken), "{\"stream\":\"delivery\",\"wait_ms\":0}").get(0);
        assertThat(third.path("data").path("delivery_id").asText()).isEqualTo(deliveryId);
        String lease3 = third.path("data").path("lease_id").asText();
        pushData(bearer(pollToken), "delivery.report",
                "{\"delivery_id\":\"" + deliveryId + "\",\"lease_id\":\"" + lease3 + "\",\"outcome\":\"ack\"}");
        assertThat(deliveryStatus(admin, subscriptionId, deliveryId)).isEqualTo("DELIVERED");

        // 误投重投：仅 DELIVERED 可重投（再投一次 → 10402）
        JsonNode redelivered = pushData(admin, "delivery.redeliver", "{\"delivery_id\":\"" + deliveryId + "\"}");
        assertThat(redelivered.path("delivery_id").asText()).isEqualTo(deliveryId);
        assertThat(pushOne(admin, "delivery.redeliver", "{\"delivery_id\":\"" + deliveryId + "\"}").path("code").asInt())
                .as("已不是 DELIVERED").isEqualTo(10402);
    }

    // ================================================================== 拉取：参数与长轮询

    @Test
    void pullRequestValidationMatchesTheDocumentedErrorCodes() {
        String admin = bearer(admin());
        Client client = client();

        String consumer = bearer(pushData(admin, "consumer.create",
                "{\"name\":\"" + NAME_PREFIX + "val_" + uid() + "\",\"enable_poll\":true,\"enable_webhook\":false}")
                .path("poll_token").asText());
        // {请求体, 期望码, 发起主体}：参数错误先于取件，data 恒为 null
        for (String[] body : List.of(
                new String[]{"{\"stream\":\"inbox\"}", "10102", admin},
                new String[]{"{\"stream\":\"task\",\"limit\":0}", "10102", client.bearer()},
                new String[]{"{\"stream\":\"task\",\"limit\":11}", "10102", client.bearer()},
                new String[]{"{\"stream\":\"task\",\"limit\":\"abc\"}", "10102", client.bearer()},
                new String[]{"{\"stream\":\"task\",\"limit\":1.5}", "10102", client.bearer()},
                new String[]{"{\"stream\":\"task\",\"limit\":99999999999}", "10102", client.bearer()},
                new String[]{"{\"stream\":\"task\",\"limit\":10,\"wait_ms\":30001}", "10102", client.bearer()},
                new String[]{"{\"stream\":\"task\",\"wait_ms\":-1}", "10102", client.bearer()},
                new String[]{"{\"stream\":\"event\",\"limit\":501}", "10102", admin},
                new String[]{"{\"stream\":\"event\",\"wait_ms\":30001}", "10102", admin},
                new String[]{"{\"stream\":\"task\",\"cursor\":\"MTA\"}", "10102", client.bearer()},
                new String[]{"{\"stream\":\"event\",\"cursor\":\"not-a-cursor\"}", "10102", admin},
                new String[]{"{\"stream\":\"event\",\"filter\":[]}", "10102", admin},
                new String[]{"{\"stream\":\"event\",\"filter\":{\"types\":\"message.created\"}}", "10102", admin},
                new String[]{"{\"stream\":\"event\",\"filter\":{\"types\":[\"no_such_event\"]}}", "10102", admin},
                new String[]{"{\"stream\":\"event\",\"filter\":{\"types\":[null]}}", "10102", admin},
                new String[]{"{\"stream\":\"task\",\"filter\":{\"task_types\":\"PROBE\"}}", "10102", client.bearer()},
                new String[]{"{\"stream\":\"delivery\",\"filter\":{\"subscription_ids\":\"1\"}}", "10102", consumer},
                new String[]{"{\"stream\":\"delivery\",\"filter\":{\"subscription_ids\":[\"x\"]}}", "10102", consumer},
                new String[]{"{\"stream\":\"delivery\",\"filter\":{\"subscription_ids\":[999]}}", "10605", consumer})) {
            JsonNode reply = pull(body[2], body[0]);
            assertThat(reply.path("code").asInt()).as("%s → %s", body[0], body[1]).isEqualTo(Integer.parseInt(body[1]));
            assertThat(reply.path("data").isNull()).as("失败时 data 为 null: %s", body[0]).isTrue();
            assertThat(reply.path("trace_id").asText()).isNotBlank();
        }
        assertThat(pull(admin, "{}").path("code").asInt()).as("缺 stream").isEqualTo(10101);
        assertThat(pull(admin, "{\"stream\":\"\"}").path("code").asInt()).as("stream 为空串").isEqualTo(10101);
        assertThat(pull(admin, "{\"stream\":5}").path("code").asInt()).as("stream 非字符串").isEqualTo(10102);
        assertThat(pull(admin, "").path("code").asInt()).as("空请求体").isEqualTo(10103);
        assertThat(pull(admin, "not json").path("code").asInt()).isEqualTo(10103);
        assertThat(pull(admin, "[]").path("code").asInt()).as("请求体不是对象").isEqualTo(10103);
        assertThat(pull(null, "{\"stream\":\"event\"}").path("code").asInt()).as("拉取必须带令牌").isEqualTo(10200);
        assertThat(pull("Bearer nope", "{\"stream\":\"event\"}").path("code").asInt())
                .as("非 JWT 形态的令牌按 consumer_token 校验：无效 → 10300（与现有 consumer 端点同码）").isEqualTo(10300);

        // 边界值合法：数值字符串照收（同查询参数语义），缺省值落在区间内
        assertThat(pull(client.bearer(), "{\"stream\":\"task\",\"limit\":\"10\",\"wait_ms\":\"0\",\"filter\":{\"task_types\":[\"PROBE\"]}}")
                .path("code").asInt()).isZero();
        assertThat(pull(client.bearer(), "{\"stream\":\"task\"}").path("data").path("has_more").asBoolean()).isFalse();
        assertThat(pull(admin, "{\"stream\":\"event\",\"limit\":500,\"wait_ms\":1,\"filter\":{\"types\":[\"message.created\"]}}")
                .path("code").asInt()).isZero();
        assertThat(pull(admin, "{\"stream\":\"event\",\"cursor\":\"\",\"wait_ms\":0}").path("code").asInt())
                .as("空串游标视同不带游标").isZero();
        assertThat(pull(consumer, "{\"stream\":\"delivery\",\"limit\":500}").path("code").asInt()).isZero();
        assertThat(pull(client.bearer(), "{\"stream\":\"task\",\"filter\":{\"task_types\":[\"NOPE\"]}}").path("code").asInt())
                .as("未知任务类型沿用现有校验").isEqualTo(10102);
    }

    @Test
    void longPollReturnsImmediatelyWhenDataIsAlreadyAvailable() {
        Client client = client();
        String admin = bearer(admin());
        pushOne(admin, "task.create", "{\"task_type\":\"PROBE\",\"account\":\"" + client.account()
                + "\",\"target\":\"" + NAME_PREFIX + "fast_" + uid() + "\"}");

        long started = System.nanoTime();
        JsonNode envelope = pull(client.bearer(), "{\"stream\":\"task\",\"wait_ms\":5000}");
        assertThat(envelope.path("code").asInt()).isZero();

        assertThat(envelope.path("code").asInt()).isZero();
        assertThat(envelope.path("data").path("messages")).hasSize(1);
        assertThat(elapsedMs(started)).as("有货时不等满 wait_ms").isLessThan(2000);
    }

    @Test
    void longPollWakesUpAsSoonAsAJobArrives() throws Exception {
        Client client = client();
        String admin = bearer(admin());
        long started = System.nanoTime();
        MvcResult pending = mockMvc.perform(
                        MockMvcRequestBuilders.post("/v1/pull").with(localIp()).header(HttpHeaders.AUTHORIZATION, client.bearer())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"stream\":\"task\",\"wait_ms\":8000}"))
                .andReturn();
        assertThat(pending.getRequest().isAsyncStarted()).as("没货时请求进入异步挂起").isTrue();
        Thread.sleep(400);

        pushOne(admin, "task.create", "{\"task_type\":\"PROBE\",\"account\":\"" + client.account()
                + "\",\"target\":\"" + NAME_PREFIX + "wake_" + uid() + "\"}");

        JsonNode envelope = finish(pending);
        assertThat(envelope.path("code").asInt()).isZero();
        assertThat(envelope.path("data").path("messages")).hasSize(1);
        assertThat(envelope.path("data").path("messages").get(0).path("data").path("task_type").asText()).isEqualTo("PROBE");
        assertThat(elapsedMs(started)).as("任务一到就返回，不等满 8 秒").isLessThan(5000);
    }

    @Test
    void longPollReturnsAnEmptyBatchWhenNothingArrives() throws Exception {
        Client client = client();
        long started = System.nanoTime();
        MvcResult pending = mockMvc.perform(
                        MockMvcRequestBuilders.post("/v1/pull").with(localIp()).header(HttpHeaders.AUTHORIZATION, client.bearer())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"stream\":\"task\",\"wait_ms\":600}"))
                .andReturn();
        assertThat(pending.getRequest().isAsyncStarted()).isTrue();

        JsonNode envelope = finish(pending);

        assertThat(envelope.path("code").asInt()).as("超时不是错误").isZero();
        assertThat(envelope.path("data").path("stream").asText()).isEqualTo("task");
        assertThat(envelope.path("data").path("messages")).isEmpty();
        assertThat(envelope.path("data").path("has_more").asBoolean()).isFalse();
        assertThat(envelope.path("data").path("next_cursor").isNull()).isTrue();
        assertThat(envelope.path("data").path("server_time").asText()).isNotBlank();
        assertThat(envelope.path("trace_id").asText()).isNotBlank();
        assertThat(elapsedMs(started)).as("大约等到 wait_ms").isBetween(500L, 4000L);
    }

    @Test
    void pendingPullsAreCappedAndTheOverflowIsAskedToRetry() throws Exception {
        Client client = client();
        int original = properties.getMaxPendingPulls();
        properties.setMaxPendingPulls(1);
        try {
            MvcResult pending = mockMvc.perform(
                            MockMvcRequestBuilders.post("/v1/pull").with(localIp()).header(HttpHeaders.AUTHORIZATION, client.bearer())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"stream\":\"task\",\"wait_ms\":1200}"))
                    .andReturn();
            assertThat(pending.getRequest().isAsyncStarted()).as("第一个拉取进入等待队列").isTrue();

            MvcResult overflow = mockMvc.perform(
                            MockMvcRequestBuilders.post("/v1/pull").with(localIp()).header(HttpHeaders.AUTHORIZATION, client.bearer())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"stream\":\"task\",\"wait_ms\":1200}"))
                    .andReturn();
            assertThat(overflow.getRequest().isAsyncStarted()).as("超限的拉取不进入等待队列").isFalse();
            assertThat(overflow.getResponse().getStatus()).as("与限流同口径").isEqualTo(429);
            assertThat(overflow.getResponse().getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
            JsonNode body = objectMapper.readTree(overflow.getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(body.path("code").asInt()).isEqualTo(10500);
            assertThat(body.path("message").asText()).contains("上限 1");

            // 不等待的拉取不占等待位，照常成功
            assertThat(pull(client.bearer(), "{\"stream\":\"task\",\"wait_ms\":0}").path("code").asInt()).isZero();

            // 先前那个不受影响：等满 wait_ms 后以空批返回
            JsonNode envelope = finish(pending);
            assertThat(envelope.path("code").asInt()).isZero();
            assertThat(envelope.path("data").path("messages")).isEmpty();
        } finally {
            properties.setMaxPendingPulls(original);
        }
    }

    // ================================================================== 幂等 / 限流 / 隔离 / 体积上限

    @Test
    void idempotencyFollowsThePerTypeStrategy() {
        Client client = client();
        String admin = bearer(admin());

        // 存回执类型：同 mid 同载荷 → 回放首次回执（mid / ts / trace_id 属于本次响应，业务字段原样）
        String mid = "it-idem-" + uid() + uid();
        String payload = "{\"label\":\"msgit_idem_a\"}";
        JsonNode first = pushOne(admin, msgMid(mid, "reg_code.issue", payload));
        assertThat(first.path("code").asInt()).isZero();
        JsonNode replay = pushOne(admin, msgMid(mid, "reg_code.issue", payload));
        assertThat(replay.path("code").asInt()).isZero();
        assertThat(replay.path("reply_to").asText()).isEqualTo(mid);
        assertThat(replay.path("mid").asText()).matches(SERVER_MID).isNotEqualTo(first.path("mid").asText());
        assertThat(replay.path("data")).as("业务字段与首次回执相同").isEqualTo(first.path("data"));
        int issued = 0;
        for (JsonNode row : pushData(admin, "reg_code.list", "{\"page_size\":100}").path("list")) {
            if ("msgit_idem_a".equals(row.path("label").asText())) {
                issued++;
            }
        }
        assertThat(issued).as("回放不重复执行：只发过一次注册码").isEqualTo(1);

        // 查询不存回执：同一个 mid 的查询每次都读最新数据（轮询型查询不会把幂等存储占满）
        String queryMid = "it-idem-" + uid() + uid();
        String listCodes = "{\"page_size\":100}";
        assertThat(countRows(pushOne(admin, msgMid(queryMid, "reg_code.list", listCodes)).path("data").path("list"),
                "label", "msgit_idem_q")).isZero();
        pushOne(admin, msgMid("it-" + uid() + uid(), "reg_code.issue", "{\"label\":\"msgit_idem_q\"}"));
        assertThat(countRows(pushOne(admin, msgMid(queryMid, "reg_code.list", listCodes)).path("data").path("list"),
                "label", "msgit_idem_q")).isEqualTo(1);

        // 载荷比较看语义不看字节：键序与空白不同仍是同一载荷
        assertThat(pushOne(admin, msgMid(mid, "reg_code.issue", "{ \"label\" :  \"msgit_idem_a\" }")).path("data"))
                .isEqualTo(first.path("data"));

        // 同 mid 异载荷 → 10501，整条消息不再执行
        JsonNode conflict = pushOne(admin, msgMid(mid, "reg_code.issue", "{\"label\":\"msgit_idem_b\"}"));
        assertThat(conflict.path("code").asInt()).isEqualTo(10501);
        assertThat(conflict.path("error").get(0).path("code").asText()).isEqualTo("DUPLICATE_SUBMIT");
        assertThat(conflict.path("error").get(0).path("field").asText()).isEqualTo("mid");
        assertThat(conflict.path("data").isNull()).isTrue();

        // 幂等键按主体隔离：同一个 mid 换一个主体，是另一条请求
        JsonNode other = pushOne(bearer(admin()), msgMid(mid, "reg_code.issue", "{\"label\":\"msgit_idem_c\"}"));
        assertThat(other.path("code").asInt()).isZero();
        assertThat(other.path("data").path("code").asText()).isNotEqualTo(first.path("data").path("code").asText());

        // 自然幂等类型（上报类）：同 mid 每次都执行，不存回执
        String beat = "it-idem-" + uid() + uid();
        String heartbeat = "{\"account\":\"" + client.account() + "\",\"hostname\":\"h1\"}";
        assertThat(pushOne(client.bearer(), msgMid(beat, "heartbeat.report", heartbeat)).path("code").asInt()).isZero();
        assertThat(pushOne(client.bearer(), msgMid(beat, "heartbeat.report", heartbeat)).path("code").asInt()).isZero();
    }

    @Test
    void eachTypeHasItsOwnPerMinuteQuotaPerClientIp() throws Exception {
        Client client = client();
        String admin = bearer(admin());
        String ip = "198.51.100." + (1 + new java.util.Random().nextInt(200));   // 每次运行一个新地址：窗口跨运行存续
        String relations = "{\"account\":\"" + client.account() + "\",\"contacts\":[],\"groups\":[],"
                + "\"group_members\":[],\"labels\":[],\"label_members\":[],\"conversations\":[]}";

        for (int i = 1; i <= 6; i++) {             // relation.report 6 次 / 分钟
            JsonNode reply = pushFrom(ip, client.bearer(), msg("relation.report", relations));
            assertThat(reply.path("code").asInt()).as("第 %s 次", i).isZero();
        }
        JsonNode limited = pushFrom(ip, client.bearer(), msg("relation.report", relations));
        assertThat(limited.path("code").asInt()).as("第 7 次被限流").isEqualTo(10500);
        assertThat(limited.path("error").get(0).path("code").asText()).isEqualTo("RATE_LIMITED");
        assertThat(limited.path("data").isNull()).isTrue();

        // 配额跟着类型走：同一 IP 发别的类型照常；也跟着来源 IP 走：另一地址发同一类型照常
        assertThat(pushFrom(ip, admin, msg("status.get", null)).path("code").asInt()).isZero();
        assertThat(pushFrom("198.51.100.250", client.bearer(), msg("relation.report", relations)).path("code").asInt())
                .isZero();
    }

    /** 从指定来源地址推送一条消息，返回回执（同时校验限流时的 HTTP 语义）。 */
    private JsonNode pushFrom(String clientIp, String authorization, ObjectNode message) throws Exception {
        org.springframework.test.web.servlet.MvcResult result = mockMvc.perform(
                        MockMvcRequestBuilders.post("/v1/push").with(localIp()).header("X-Forwarded-For", clientIp)
                                .header(HttpHeaders.AUTHORIZATION, authorization)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.createObjectNode().set("messages", batch(message)).toString()))
                .andReturn();
        JsonNode envelope = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        JsonNode reply = envelope.path("data").path("replies").get(0);
        if (reply.path("code").asInt() == 10500) {
            assertThat(result.getResponse().getStatus()).as("推送被限流仍是 HTTP 200，码在回执里").isEqualTo(200);
            assertThat(envelope.path("code").asInt()).isEqualTo(10700);
            assertThat(Integer.parseInt(result.getResponse().getHeader(HttpHeaders.RETRY_AFTER))).isBetween(1, 60);
        } else {
            assertThat(result.getResponse().getHeader(HttpHeaders.RETRY_AFTER)).as("未被限流不带 Retry-After").isNull();
        }
        return reply;
    }

    @Test
    void principalsOnlySeeTheirOwnData() {
        Client a = client();
        Client b = client();
        String admin = bearer(admin());
        String taskId = pushData(admin, "task.create", "{\"task_type\":\"PROBE\",\"account\":\"" + a.account()
                + "\",\"target\":\"" + NAME_PREFIX + "iso_" + uid() + "\"}").path("task_id").asText();

        assertThat(pullMessages(b.bearer(), "{\"stream\":\"task\"}")).as("b 拉不到 a 的任务").isEmpty();
        JsonNode task = pullMessages(a.bearer(), "{\"stream\":\"task\"}").get(0);
        String lease = task.path("data").path("lease_id").asText();

        // b 拿着 a 的 task_id 与 lease 也续不了租、汇报不了：10300（与现有端点同码）
        assertThat(pushOne(b.bearer(), "task.renew", "{\"task_id\":\"" + taskId + "\",\"lease_id\":\"" + lease + "\"}")
                .path("code").asInt()).isEqualTo(10300);
        assertThat(pushOne(b.bearer(), "task.report", "{\"task_id\":\"" + taskId + "\",\"lease_id\":\"" + lease
                + "\",\"outcome\":\"failed\",\"error\":\"x\"}").path("code").asInt()).isEqualTo(10300);
        assertThat(pushOne(a.bearer(), "task.renew", "{\"task_id\":\"" + taskId + "\",\"lease_id\":\"" + lease + "\"}")
                .path("data").path("task_status").asText()).as("a 自己可以").isEqualTo("RUNNING");

        // client 的主体来自令牌的 account claim：载荷里写别人的账号也改不了归属
        assertThat(pushOne(b.bearer(), "heartbeat.report", "{\"account\":\"" + a.account() + "\",\"hostname\":\"x\"}")
                .path("code").asInt()).isEqualTo(10300);
    }

    @Test
    void oversizedBodiesAreRejectedBeforeTheyCanBeParsed() throws Exception {
        String admin = bearer(admin());
        long max = properties.getMaxPushBodyBytes();

        // gzip 炸弹：约 65 KB 的压缩包，解压后是 64 MiB + 1 字节的零
        java.io.ByteArrayOutputStream compressed = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gzip = new java.util.zip.GZIPOutputStream(compressed)) {
            gzip.write(new byte[(int) max + 1]);
        }
        assertThat(compressed.size()).as("压缩包本身很小").isLessThan(256 * 1024);
        org.springframework.test.web.servlet.MvcResult bomb = mockMvc.perform(
                        MockMvcRequestBuilders.post("/v1/push").with(localIp()).header(HttpHeaders.AUTHORIZATION, admin)
                                .header(HttpHeaders.CONTENT_ENCODING, "gzip").contentType(MediaType.APPLICATION_JSON)
                                .content(compressed.toByteArray()))
                .andReturn();
        JsonNode bombEnvelope = objectMapper.readTree(bomb.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(bomb.getResponse().getStatus()).isEqualTo(200);
        assertThat(bombEnvelope.path("code").asInt()).as("解压后超限 → 批级 10505").isEqualTo(10505);
        assertThat(bombEnvelope.path("data").isNull()).isTrue();

        // 未压缩的巨体：按声明长度直接拒，一个字节都不解析
        org.springframework.test.web.servlet.MvcResult plain = mockMvc.perform(
                        MockMvcRequestBuilders.post("/v1/push").with(localIp()).header(HttpHeaders.AUTHORIZATION, admin)
                                .contentType(MediaType.APPLICATION_JSON).content(new byte[(int) max + 1]))
                .andReturn();
        assertThat(objectMapper.readTree(plain.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("code").asInt()).as("未压缩巨体 → 10505").isEqualTo(10505);

        // 正常大小的 gzip 请求照常
        java.io.ByteArrayOutputStream fits = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gzip = new java.util.zip.GZIPOutputStream(fits)) {
            gzip.write(objectMapper.createObjectNode().set("messages", batch(msg("status.get", null))).toString()
                    .getBytes(StandardCharsets.UTF_8));
        }
        org.springframework.test.web.servlet.MvcResult ok = mockMvc.perform(
                        MockMvcRequestBuilders.post("/v1/push").with(localIp()).header(HttpHeaders.AUTHORIZATION, admin)
                                .header(HttpHeaders.CONTENT_ENCODING, "gzip").contentType(MediaType.APPLICATION_JSON)
                                .content(fits.toByteArray()))
                .andReturn();
        assertThat(objectMapper.readTree(ok.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("code").asInt()).isZero();
    }

    // ================================================================== blob

    @Test
    void blobPutAndGetInlineBytesMatchTheByteChannel() throws Exception {
        Client client = client();
        String admin = bearer(admin());
        byte[] content = ("blob via message api " + uid()).getBytes(StandardCharsets.UTF_8);
        String sha = sha256Of(new String(content, StandardCharsets.UTF_8));
        String base64 = Base64.getEncoder().encodeToString(content);

        JsonNode stored = pushOne(client.bearer(), "blob.put",
                "{\"sha256\":\"" + sha + "\",\"size\":" + content.length + ",\"content_base64\":\"" + base64 + "\"}");
        assertThat(stored.path("code").asInt()).isZero();
        assertThat(fieldNames(stored.path("data"))).containsExactlyInAnyOrder("sha256", "status", "size");
        assertThat(stored.path("data").path("status").asText()).isEqualTo("stored");
        assertThat(stored.path("data").path("size").asText()).as("Long → String").isEqualTo(String.valueOf(content.length));

        JsonNode exists = pushOne(client.bearer(), "blob.put", "{\"sha256\":\"" + sha + "\",\"content_base64\":\"" + base64 + "\"}");
        assertThat(exists.path("data").path("status").asText()).as("内容寻址：重复上传幂等").isEqualTo("exists");

        // 与字节通道等价：旧 PUT 对同一内容回 exists，旧 GET 回同一串字节
        MvcResult put = mockMvc.perform(MockMvcRequestBuilders
                        .put("/v1/blobs/" + sha).with(localIp()).header(HttpHeaders.AUTHORIZATION, client.bearer())
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(content))
                .andReturn();
        JsonNode putOld = objectMapper.readTree(put.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(putOld.path("code").asInt()).isZero();
        assertThat(putOld.path("data")).isEqualTo(exists.path("data"));
        MvcResult get = mockMvc.perform(
                        MockMvcRequestBuilders.get("/v1/blobs/" + sha).with(localIp()).header(HttpHeaders.AUTHORIZATION, admin))
                .andReturn();
        assertThat(get.getResponse().getContentAsByteArray()).isEqualTo(content);

        JsonNode got = pushOne(admin, "blob.get", "{\"sha256\":\"" + sha + "\"}");
        assertThat(got.path("code").asInt()).isZero();
        assertThat(fieldNames(got.path("data"))).containsExactlyInAnyOrder("sha256", "size", "content_base64");
        assertThat(got.path("data").path("content_base64").asText()).isEqualTo(base64);
        assertThat(got.path("data").path("size").asText()).isEqualTo(String.valueOf(content.length));
        assertThat(pushOne(admin, "blob.get", "{\"sha256\":\"" + sha + "\",\"binary\":true}").path("data")
                .has("content_base64")).as("binary=true 时不内联（字节另走二进制帧）").isFalse();
        JsonNode notInline = pushOne(admin, "blob.get", "{\"sha256\":\"" + sha + "\",\"inline_max_bytes\":4}");
        assertThat(notInline.path("data").has("content_base64")).as("超过内联上限不带字节").isFalse();
        assertThat(notInline.path("data").path("size").asText()).isEqualTo(String.valueOf(content.length));
        assertThat(pushOne(admin, "blob.get", "{\"sha256\":\"" + sha + "\",\"inline_max_bytes\":" + Long.MAX_VALUE + "}")
                .path("data").path("content_base64").asText()).as("超过硬上限按硬上限计，不报错").isEqualTo(base64);
        assertThat(pushOne(admin, "blob.get", "{\"sha256\":\"" + sha + "\",\"inline_max_bytes\":-1}").path("code").asInt())
                .isEqualTo(10102);
        assertThat(pushOne(admin, "blob.get", "{\"sha256\":\"" + sha + "\",\"inline_max_bytes\":\"big\"}").path("code").asInt())
                .isEqualTo(10102);

        assertThat(pushOne(client.bearer(), "blob.put", "{\"sha256\":\"" + sha + "\"}").path("code").asInt())
                .as("HTTP 下缺 content_base64").isEqualTo(10101);
        assertThat(pushOne(client.bearer(), "blob.put", "{\"sha256\":\"nothex\",\"content_base64\":\"QQ==\"}").path("code").asInt())
                .isEqualTo(10102);
        String other = sha256Of("other");
        assertThat(pushOne(client.bearer(), "blob.put", "{\"sha256\":\"" + other + "\",\"content_base64\":\"" + base64 + "\"}")
                .path("code").asInt()).as("字节与 sha256 不符").isEqualTo(10602);
        assertThat(pushOne(admin, "blob.get", "{\"sha256\":\"" + other + "\"}").path("code").asInt()).isEqualTo(10400);
        purgeBlob(sha);
    }

    /** blob 是内容寻址的落盘数据：测试结束即删行删文件，不在共享环境里留垃圾。 */
    private void purgeBlob(String sha) throws Exception {
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement("DELETE FROM wx_blob WHERE sha256 = ?")) {
            statement.setString(1, sha);
            statement.executeUpdate();
        }
        java.nio.file.Path file = java.nio.file.Path.of("data", "blobs", sha.substring(0, 2), sha.substring(2, 4), sha);
        java.nio.file.Files.deleteIfExists(file);
    }

    private JsonNode pushOneRaw(String authorization, ObjectNode message) {
        return push(authorization, message).path("data").path("replies").get(0);
    }

    // ================================================================== 助手

    /** 等待异步拉取完成并取最终响应。 */
    private JsonNode finish(MvcResult pending) throws Exception {
        pending.getAsyncResult(15_000);
        return objectMapper.readTree(mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(pending)).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new TreeSet<>();
        if (node != null && node.isObject()) {
            node.fieldNames().forEachRemaining(names::add);
        }
        return names;
    }

    /** 某订阅下一行投递的当前状态（admin 视角，带断言信息）。 */
    private String deliveryStatus(String admin, String subscriptionId, String deliveryId) {
        JsonNode list = pushData(admin, "delivery.list", "{\"subscription_id\":\"" + subscriptionId + "\"}").path("list");
        return rowsWhere(list, "id", deliveryId).get(0).path("status").asText();
    }

    private static int countRows(JsonNode list, String field, String value) {
        int count = 0;
        for (JsonNode row : list) {
            if (value.equals(row.path(field).asText())) {
                count++;
            }
        }
        return count;
    }

    private static JsonNode rowsWhere(JsonNode list, String field, String value) {
        ArrayNode out = objectMapper().createArrayNode();
        for (JsonNode row : list) {
            if (value.equals(row.path(field).asText())) {
                out.add(row);
            }
        }
        return out;
    }

    private static com.fasterxml.jackson.databind.ObjectMapper objectMapper() {
        return new com.fasterxml.jackson.databind.ObjectMapper();
    }
}
