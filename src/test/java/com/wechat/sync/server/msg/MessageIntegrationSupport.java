package com.wechat.sync.server.msg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wechat.sync.server.account.dto.AccountRegisterRequest;
import com.wechat.sync.server.account.dto.AccountTokenRequest;
import com.wechat.sync.server.account.dto.AccountTokenVO;
import com.wechat.sync.server.account.service.AccountService;
import com.wechat.sync.server.account.service.TokenService;
import com.wechat.sync.server.subscription.service.SubscriptionMatcher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;

/**
 * 消息化接口集成测试的公共底座：同一套 {@code @SpringBootTest} 配置（共享 Spring 上下文缓存）、
 * 测试账号与令牌、HTTP 调用助手（自动跟进异步结果）、数据清理。
 *
 * <p><b>数据卫生</b>（先例 TaskDispatchIntegrationTest / SubscriptionDeliveryIntegrationTest 口径）：
 * 账号 {@code wxid_msgit_*}、会话 / 计划目标 / 订阅名 / 注册码备注 {@code msgit_*}、消费者 {@code msgit_*}；
 * 类前后各清一遍。事件表是派生数据，保留到保留期清理，不在清理范围内。
 */
@SpringBootTest(properties = "spring.test.context.failure.threshold=2")
@AutoConfigureMockMvc
abstract class MessageIntegrationSupport {

    static final String ACC_PREFIX = "wxid_msgit_";
    static final String NAME_PREFIX = "msgit_";

    /** 回执 / 下发的服务端 mid。 */
    static final Pattern SERVER_MID = Pattern.compile("^[sd]-[0-9A-HJKMNP-TV-Z]{26}$");

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired TokenService tokenService;
    @Autowired AccountService accountService;
    @Autowired SubscriptionMatcher matcher;
    @Autowired DataSource dataSource;
    @Autowired MessageProperties properties;

    /** 一个测试用 client：账号 + access / refresh 令牌。 */
    record Client(String account, String accessToken, String refreshToken) {
        String bearer() {
            return "Bearer " + accessToken;
        }
    }

    static String uid() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    static String chat() {
        return NAME_PREFIX + uid();
    }

    /** 注册一个测试账号并签发 client 令牌对。 */
    Client client() {
        String account = ACC_PREFIX + uid();
        accountService.register(new AccountRegisterRequest(account, "wxid_" + uid()));
        AccountTokenVO token = tokenService.issueForAccount(account, AccountTokenRequest.DEFAULT_TTL_SECONDS);
        return new Client(account, token.accessToken(), token.refreshToken());
    }

    /** 签一枚 admin 令牌（每个测试独立 uid，互不踢下线）。 */
    String admin() {
        return tokenService.issueAdminToken("msgit_admin_" + uid(), null).accessToken();
    }

    static String bearer(String token) {
        return "Bearer " + token;
    }

    // ------------------------------------------------------------------ 消息构造

    /** 一条请求消息：mid 自动生成（28 字符，满足 8–64 的约束），ts 取当前毫秒。 */
    ObjectNode msg(String type, String dataJson) {
        return msgMid("it-" + UUID.randomUUID().toString().replace("-", ""), type, dataJson);
    }

    ObjectNode msgMid(String mid, String type, String dataJson) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("v", 1);
        node.put("mid", mid);
        node.put("type", type);
        node.put("ts", String.valueOf(System.currentTimeMillis()));
        if (dataJson != null) {
            try {
                node.set("data", objectMapper.readTree(dataJson));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        return node;
    }

    ArrayNode batch(ObjectNode... messages) {
        ArrayNode array = objectMapper.createArrayNode();
        for (ObjectNode message : messages) {
            array.add(message);
        }
        return array;
    }

    /** 一条合法的消息批上报载荷（一个会话、一条文本消息）。 */
    String report(String account, String chatUsername, long localId, String body, long createTimeRaw) {
        return "{\"account\":\"" + account + "\",\"batch_ref\":\"" + NAME_PREFIX + uid() + "\",\"chats\":[{"
                + "\"chat_username\":\"" + chatUsername + "\","
                + "\"cursor\":{\"shard\":\"db/MSG0.db\",\"max_local_id\":" + localId + ",\"max_sort_seq\":" + (localId * 10)
                + "},"
                + "\"messages\":[{\"shard\":\"db/MSG0.db\",\"local_id\":" + localId + ",\"sort_seq\":" + (localId * 10) + ","
                + "\"create_time_raw\":" + createTimeRaw + ",\"type_code\":\"1\",\"type_name\":\"文本\","
                + "\"sender_username\":\"" + account + "\",\"body\":\"" + body + "\","
                + "\"content_sha256\":\"" + sha256Of(localId + ":" + chatUsername) + "\",\"is_revoked\":false,"
                + "\"attachments\":[]}]}]}";
    }

    static String sha256Of(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ HTTP

    /**
     * 把请求的来源地址定成 127.0.0.1（限流白名单）：MockMvc 缺省的 remoteAddr 是 {@code localhost}，
     * 不在白名单里，测试流量会真的消耗按类型的配额（Redis 里的滑动窗口跨测试运行存续，
     * 连跑两遍就会撞 {@code auth.register} 6 次/分钟这类小配额）。自己拼请求的测试请带上 {@code .with(localIp())}。
     */
    static org.springframework.test.web.servlet.request.RequestPostProcessor localIp() {
        return request -> {
            request.setRemoteAddr("127.0.0.1");
            return request;
        };
    }

    private static MockHttpServletRequestBuilder bearer(MockHttpServletRequestBuilder request, String authorization) {
        if (authorization != null) {
            request.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        return request.with(localIp());
    }

    /** 推送一批（原始 JSON 文本），返回外层信封。 */
    JsonNode pushRaw(String authorization, String body) {
        return http(bearer(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/v1/push").contentType(MediaType.APPLICATION_JSON).content(body), authorization));
    }

    /** 推送一批消息，返回外层信封。 */
    JsonNode push(String authorization, ObjectNode... messages) {
        ArrayNode array = objectMapper.createArrayNode();
        for (ObjectNode message : messages) {
            array.add(message);
        }
        return pushRaw(authorization, objectMapper.createObjectNode().set("messages", array).toString());
    }

    /** 推送并断言外层 code=0，返回回执数组。 */
    JsonNode pushOk(String authorization, ObjectNode... messages) {
        JsonNode envelope = push(authorization, messages);
        org.assertj.core.api.Assertions.assertThat(envelope.path("code").asInt(-1))
                .as("推送外层 code（replies=%s）", envelope.path("data").path("replies")).isZero();
        return envelope.path("data").path("replies");
    }

    /** 推送一条，返回它的回执（不断言成功——失败路径的测试要看回执里的码）。 */
    JsonNode pushOne(String authorization, String type, String dataJson) {
        return pushOne(authorization, msg(type, dataJson));
    }

    /** 同上，载荷是已构造好的 JSON 对象。 */
    JsonNode pushOne(String authorization, String type, ObjectNode data) {
        return pushOne(authorization, msg(type, data == null ? null : data.toString()));
    }

    /** 推送一条已经构造好的消息（指定 {@code mid} 时用），返回它的回执。 */
    JsonNode pushOne(String authorization, ObjectNode message) {
        return push(authorization, message).path("data").path("replies").get(0);
    }

    /** 同上，载荷是已构造好的 JSON 对象。 */
    JsonNode pushData(String authorization, String type, ObjectNode data) {
        return pushData(authorization, type, data == null ? null : data.toString());
    }

    /** 推送一条并断言回执成功，返回回执 data。 */
    JsonNode pushData(String authorization, String type, String dataJson) {
        JsonNode reply = pushOne(authorization, type, dataJson);
        org.assertj.core.api.Assertions.assertThat(reply.path("code").asInt(-1))
                .as("%s 回执", type).isZero();
        return reply.path("data");
    }

    /** 拉取（自动等待异步长轮询完成）。 */
    JsonNode pull(String authorization, String body) {
        return http(bearer(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/v1/pull").contentType(MediaType.APPLICATION_JSON).content(body), authorization));
    }

    /** 拉取并断言成功，返回响应 data（{@code {stream, has_more, next_cursor, server_time, messages[]}}）。 */
    JsonNode pullData(String authorization, String body) {
        JsonNode envelope = pull(authorization, body);
        org.assertj.core.api.Assertions.assertThat(envelope.path("code").asInt(-1))
                .as("拉取 %s 的信封", body).isZero();
        return envelope.path("data");
    }

    /** 拉取并断言成功，返回下发消息数组。 */
    JsonNode pullMessages(String authorization, String body) {
        return pullData(authorization, body).path("messages");
    }

    /** GET 一个 REST 入口（blob 字节通道、Actuator）并解析响应体。 */
    JsonNode get(String path, String authorization) {
        return http(bearer(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path), authorization));
    }

    /** 执行请求；若是异步长轮询，等到结果后再派发一次取最终响应。 */
    JsonNode http(MockHttpServletRequestBuilder request) {
        try {
            MvcResult started = mockMvc.perform(request).andReturn();
            if (started.getRequest().isAsyncStarted()) {
                started.getAsyncResult(15_000);
                started = mockMvc.perform(asyncDispatch(started)).andReturn();
            }
            String content = started.getResponse().getContentAsString(StandardCharsets.UTF_8);
            return content.isEmpty() ? objectMapper.createObjectNode() : objectMapper.readTree(content);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ 数据清理

    void purge() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            for (String sql : new String[]{
                    "DELETE FROM wx_subscription_delivery WHERE subscription_id IN "
                            + "(SELECT id FROM wx_subscription WHERE name LIKE '" + NAME_PREFIX + "%')",
                    "DELETE FROM wx_subscription WHERE name LIKE '" + NAME_PREFIX + "%'",
                    "DELETE FROM wx_subscription WHERE consumer_id IN "
                            + "(SELECT id FROM wx_consumer WHERE name LIKE '" + NAME_PREFIX + "%')",
                    "DELETE FROM wx_consumer WHERE name LIKE '" + NAME_PREFIX + "%'",
                    "DELETE FROM wx_task_run WHERE task_id IN "
                            + "(SELECT id FROM wx_task WHERE account LIKE '" + ACC_PREFIX + "%')",
                    "DELETE FROM wx_task WHERE account LIKE '" + ACC_PREFIX + "%'",
                    "DELETE FROM wx_task_schedule WHERE account LIKE '" + ACC_PREFIX + "%' OR target LIKE '"
                            + NAME_PREFIX + "%'",
                    "DELETE FROM wx_reg_code WHERE label LIKE '" + NAME_PREFIX + "%' OR account LIKE '"
                            + ACC_PREFIX + "%' OR used_by LIKE '" + ACC_PREFIX + "%'",
                    "DELETE FROM wx_message_attachment WHERE message_id IN "
                            + "(SELECT id FROM wx_message WHERE chat_username LIKE '" + NAME_PREFIX + "%')",
                    "DELETE FROM wx_merge_log WHERE kept_id IN "
                            + "(SELECT id FROM wx_message WHERE chat_username LIKE '" + NAME_PREFIX + "%')",
                    "DELETE FROM wx_message_source_rel WHERE account LIKE '" + ACC_PREFIX + "%'",
                    "DELETE FROM wx_message WHERE chat_username LIKE '" + NAME_PREFIX + "%'",
                    "DELETE FROM wx_sync_cursor WHERE account LIKE '" + ACC_PREFIX + "%'",
                    "DELETE FROM wx_ingest_batch_log WHERE account LIKE '" + ACC_PREFIX + "%'",
                    "DELETE FROM wx_conversation WHERE account LIKE '" + ACC_PREFIX + "%'",
                    // 联系人 / 群 / 群成员是上报流程带出来的，同样按测试前缀清
                    "DELETE FROM wx_group_member_rel WHERE account LIKE '" + ACC_PREFIX + "%'"
                            + " OR group_username LIKE '" + NAME_PREFIX + "%'",
                    "DELETE FROM wx_group WHERE account LIKE '" + ACC_PREFIX + "%'"
                            + " OR username LIKE '" + NAME_PREFIX + "%'",
                    "DELETE FROM wx_contact WHERE account LIKE '" + ACC_PREFIX + "%'"
                            + " OR username LIKE '" + NAME_PREFIX + "%'",
                    "DELETE FROM wx_account WHERE account LIKE '" + ACC_PREFIX + "%'"}) {
                statement.execute(sql);
            }
        }
    }
}
