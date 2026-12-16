package com.wechat.sync.server.msg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wechat.sync.server.msg.event.EventRetentionJob;
import com.wechat.sync.server.msg.event.mapper.WxEventLogMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code event} 流端到端（真库 + 真 Redis）：三类事件的产生点与因果次序、游标的连续性与过滤语义、
 * 长轮询唤醒、保留期清理与游标过期（MESSAGE_API_DESIGN §5.5 / §6.2 / §9 实现要点 1）。
 *
 * <p>事件是事务性发件箱：业务写入与事件行同事务提交，{@code id} 序即提交序（事务级 advisory lock）。
 * 这里的每条断言都对着真实落库的事件行。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MessageEventStreamIntegrationTest extends MessageIntegrationSupport {

    private static final Pattern EVENT_MID = Pattern.compile("^e-[0-9A-HJKMNP-TV-Z]{26}$");

    /** {@code data} 里的一段原始 JSON。 */
    private record Raw(String json) {
    }

    @Autowired
    WxEventLogMapper eventLogMapper;

    private String adminBearer;

    @BeforeAll
    @AfterAll
    void purgeTestData() throws Exception {
        purge();
        adminBearer = bearer(admin());
    }

    // ================================================================== 产生点与因果次序

    @Test
    void ingestPublishesMessageCreatedOnlyForFreshMessages() {
        Client client = client();
        String cursor = tail();
        long now = System.currentTimeMillis() / 1000;
        long localId = System.currentTimeMillis() % 1_000_000_000L;
        String chat = chat();
        String freshMessageId = pushData(client.bearer(), "message.report",
                report(client.account(), chat, localId, "fresh", now)).path("results").get(0).path("message_id").asText();
        // 历史回填（create_time 偏旧）与幂等重放都不产生事件
        pushData(client.bearer(), "message.report",
                report(client.account(), chat, localId + 1, "history", now - 3 * 86400L));
        pushData(client.bearer(), "message.report", report(client.account(), chat, localId, "fresh", now));

        // 只核对本测试会话的 message.created；真实全局订阅产生的 delivery.changed 不属于这个断言。
        List<JsonNode> events = eventsAfter(cursor).stream()
                .filter(e -> "message.created".equals(e.path("type").asText())
                        && chat.equals(e.path("data").path("chat_username").asText())).toList();

        assertThat(types(events)).containsExactly("message.created");
        JsonNode event = events.get(0);
        assertThat(event.path("v").asInt()).isEqualTo(1);
        assertThat(event.path("mid").asText()).matches(EVENT_MID);
        assertThat(event.path("ts").asText()).matches("^[0-9]{13}$");
        assertThat(event.path("seq").asText()).matches("[0-9]+");
        assertThat(event.has("reply_to")).as("下发不是回执").isFalse();
        assertThat(event.has("code")).isFalse();
        assertThat(event.has("message")).isFalse();
        assertThat(event.has("trace_id")).as("事件没有请求上下文，不带 trace_id").isFalse();
        // data 的消息字段同 delivery.dispatch.data.message，另带来源账号供聊天页隔离同名会话
        JsonNode data = event.path("data");
        assertThat(data.path("id").asText()).isEqualTo(freshMessageId);
        assertThat(data.path("chat_username").asText()).isEqualTo(chat);
        assertThat(data.path("body").asText()).isEqualTo("fresh");
        assertThat(data.path("sender_username").asText()).isEqualTo(client.account());
        assertThat(data.path("source_accounts")).extracting(JsonNode::asText).containsExactly(client.account());
    }

    @Test
    void taskLifecyclePublishesTaskChangedInCausalOrder() {
        Client client = client();
        String cursor = tail();
        String task1 = createTask(client, "ev1");
        JsonNode claim1 = pullMessages(client.bearer(), "{\"stream\":\"task\"}").get(0);     // PENDING → DISPATCHED
        String lease1 = claim1.path("data").path("lease_id").asText();
        assertThat(claim1.path("data").path("task_id").asText()).isEqualTo(task1);
        pushData(client.bearer(), "task.renew", obj("task_id", task1, "lease_id", lease1));
        pushData(client.bearer(), "task.report",
                obj("task_id", task1, "lease_id", lease1, "outcome", "succeeded", "result", new Raw("{}")));
        String task2 = createTask(client, "ev2");
        JsonNode claim2 = pullMessages(client.bearer(), "{\"stream\":\"task\"}").get(0);
        String lease2 = claim2.path("data").path("lease_id").asText();
        assertThat(claim2.path("data").path("task_id").asText()).isEqualTo(task2);
        pushData(client.bearer(), "task.report", obj("task_id", task2, "lease_id", lease2, "outcome", "failed",
                "error", "boom", "retryable", false));
        pushData(adminBearer, "task.reset", obj("task_id", task2));
        String task3 = createTask(client, "ev3");
        pushData(adminBearer, "task.cancel", obj("task_id", task3));

        List<JsonNode> events = eventsAfter(cursor);

        assertThat(types(events)).as("这一段只有任务在变").containsOnly("task.changed");
        assertThat(statuses(events, task1)).containsExactly("PENDING", "DISPATCHED", "RUNNING", "SUCCEEDED");
        assertThat(statuses(events, task2)).containsExactly("PENDING", "DISPATCHED", "DEAD", "PENDING");
        assertThat(statuses(events, task3)).containsExactly("PENDING", "CANCELLED");
        assertThat(events).as("4 + 4 + 2 条").hasSize(10);
        assertStrictlyIncreasing(seqs(events));
        JsonNode created = events.get(0).path("data");
        assertThat(created.path("account").asText()).isEqualTo(client.account());
        assertThat(created.path("task_type").asText()).isEqualTo("PROBE");
        assertThat(created.path("attempts").asInt()).as("刚建：attempts=0").isZero();
        JsonNode dispatched = events.get(1).path("data");
        assertThat(dispatched.path("status").asText()).isEqualTo("DISPATCHED");
        assertThat(dispatched.path("attempts").asInt()).as("认领后 attempts=1").isEqualTo(1);
        assertThat(fieldNames(created)).containsExactlyInAnyOrder("task_id", "account", "task_type", "status", "attempts");
    }

    @Test
    void deliveryLifecyclePublishesDeliveryChangedInCausalOrder() {
        Client client = client();
        JsonNode consumer = pushData(adminBearer, "consumer.create",
                obj("name", NAME_PREFIX + "evd_" + uid(), "enable_poll", true, "enable_webhook", false));
        String chat = chat();
        String consumerId = consumer.path("id").asText();
        String pollToken = consumer.path("poll_token").asText();
        String subscriptionId = pushData(adminBearer, "subscription.create",
                obj("consumer_id", consumerId, "name", NAME_PREFIX + "sub_" + uid(),
                        "filter", chatFilter(chat), "delivery_mode", "POLL")).path("subscription").path("id").asText();
        matcher.refresh();
        String cursor = tail();
        long localId = System.currentTimeMillis() % 1_000_000_000L;
        String messageId = ingest(client, chat, localId);

        JsonNode first = pullMessages(bearer(pollToken), "{\"stream\":\"delivery\"}").get(0);   // 认领
        String deliveryId = first.path("data").path("delivery_id").asText();
        pushData(bearer(pollToken), "delivery.report", obj("delivery_id", deliveryId,
                "lease_id", first.path("data").path("lease_id").asText(), "outcome", "nack"));  // 首次 nack 立即重试
        JsonNode second = pullMessages(bearer(pollToken), "{\"stream\":\"delivery\"}").get(0);
        pushData(bearer(pollToken), "delivery.report", obj("delivery_id", deliveryId,
                "lease_id", second.path("data").path("lease_id").asText(), "outcome", "ack"));
        pushData(adminBearer, "delivery.redeliver", obj("delivery_id", deliveryId));

        List<JsonNode> events = eventsAfter(cursor);

        assertThat(types(events)).as("消息先出现，投递行随后：因果次序即事件次序").containsExactly(
                "message.created", "delivery.changed", "delivery.changed", "delivery.changed",
                "delivery.changed", "delivery.changed", "delivery.changed");
        assertThat(events.get(0).path("data").path("id").asText()).isEqualTo(messageId);
        List<JsonNode> changes = events.stream().filter(e -> "delivery.changed".equals(e.path("type").asText())).toList();
        assertThat(changes.stream().map(e -> e.path("data").path("status").asText()).toList())
                .containsExactly("PENDING", "DISPATCHED", "PENDING", "DISPATCHED", "DELIVERED", "PENDING");
        assertThat(changes.stream().map(e -> e.path("data").path("attempt").asInt()).toList())
                .as("attempt 是数值：入队 0，每次认领 +1").containsExactly(0, 1, 1, 2, 2, 2);
        for (JsonNode change : changes) {
            assertThat(change.path("data").path("delivery_id").asText()).isEqualTo(deliveryId);
            assertThat(change.path("data").path("subscription_id").asText()).isEqualTo(subscriptionId);
            assertThat(fieldNames(change.path("data"))).containsExactlyInAnyOrder(
                    "delivery_id", "subscription_id", "status", "attempt");
        }
    }

    // ================================================================== 游标语义

    @Test
    void firstPullWithoutACursorStartsAtTheTailAndHandsOutACursor() {
        Client client = client();
        String unseen = createTask(client, "unseen");
        JsonNode idle = pullData(adminBearer, "{\"stream\":\"event\",\"wait_ms\":0}");
        String before = idle.path("next_cursor").asText();
        createTask(client, "unseen2");
        // 不带游标：从当前末尾起，不回放之前发生的事件（包括刚才那条任务事件）
        JsonNode data = pullData(adminBearer, "{\"stream\":\"event\",\"wait_ms\":0}");
        assertThat(data.path("stream").asText()).isEqualTo("event");
        assertThat(data.path("messages")).isEmpty();
        assertThat(data.path("has_more").asBoolean()).isFalse();
        String cursor = data.path("next_cursor").asText();
        assertThat(cursor).as("空批也交出游标，客户端从它续读").isNotBlank().isNotEqualTo(before);
        assertThat(decode(cursor)).isGreaterThan(decode(before));
        // 之后发生的才看得到
        String seen = createTask(client, "seen");
        List<JsonNode> events = eventsAfter(cursor);
        assertThat(types(events)).containsExactly("task.changed");
        assertThat(events.get(0).path("data").path("task_id").asText()).isEqualTo(seen).isNotEqualTo(unseen);
    }

    @Test
    void cursorIsContinuousAcrossPagesAndFilteredEventsCountAsConsumed() {
        Client client = client();
        JsonNode consumer = pushData(adminBearer, "consumer.create",
                obj("name", NAME_PREFIX + "evp_" + uid(), "enable_poll", true, "enable_webhook", false));
        String pollToken = consumer.path("poll_token").asText();
        String chat = chat();
        pushData(adminBearer, "subscription.create", obj("consumer_id", consumer.path("id").asText(),
                "name", NAME_PREFIX + "sub_" + uid(), "filter", chatFilter(chat), "delivery_mode", "POLL"));
        matcher.refresh();
        long localId = System.currentTimeMillis() % 1_000_000_000L;
        String cursor = tail();
        for (int i = 0; i < 3; i++) {
            createTask(client, "page" + i);
        }
        ingest(client, chat, localId);
        for (int i = 3; i < 5; i++) {
            createTask(client, "page" + i);
        }
        ingest(client, chat, localId + 1);
        pullMessages(bearer(pollToken), "{\"stream\":\"delivery\",\"limit\":10}");     // 两条投递被认领

        List<String> expected = List.of("task.changed", "task.changed", "task.changed",
                "message.created", "delivery.changed", "task.changed", "task.changed",
                "message.created", "delivery.changed", "delivery.changed", "delivery.changed");
        List<JsonNode> all = new ArrayList<>();
        String at = cursor;
        int pages = 0;
        while (true) {
            JsonNode data = pullData(adminBearer,
                    "{\"stream\":\"event\",\"cursor\":\"" + at + "\",\"limit\":4,\"wait_ms\":0}");
            data.path("messages").forEach(all::add);
            pages++;
            assertThat(data.path("next_cursor").asText()).isNotBlank();
            if (!data.path("has_more").asBoolean()) {
                break;
            }
            assertThat(data.path("has_more").asBoolean()).isTrue();
            at = data.path("next_cursor").asText();
        }
        assertThat(types(all)).as("分页拼接后不漏不重、次序不变").containsExactlyElementsOf(expected);
        assertThat(pages).as("limit=4，11 条事件分 3 页").isEqualTo(3);
        assertStrictlyIncreasing(seqs(all));

        // 类型过滤：只取 message.created；被滤掉的事件同样算已消费（游标越过它们）
        JsonNode filtered = pullData(adminBearer, "{\"stream\":\"event\",\"cursor\":\"" + cursor
                + "\",\"limit\":10,\"wait_ms\":0,\"filter\":{\"types\":[\"message.created\"]}}");
        assertThat(types(filtered.path("messages"))).containsExactly("message.created", "message.created");
        String filteredCursor = filtered.path("next_cursor").asText();
        assertThat(decode(filteredCursor)).as("游标推进到最后一条扫描过的事件")
                .isEqualTo(all.get(all.size() - 1).path("seq").asLong());
        assertThat(eventsAfter(filteredCursor)).as("换过滤条件再用这个游标：被滤掉的不会补发").isEmpty();

        // 换过滤条件想补看，要用过滤之前的游标
        JsonNode tasksOnly = pullData(adminBearer, "{\"stream\":\"event\",\"cursor\":\"" + cursor
                + "\",\"limit\":10,\"wait_ms\":0,\"filter\":{\"types\":[\"task.changed\"]}}");
        assertThat(types(tasksOnly.path("messages"))).hasSize(5).containsOnly("task.changed");
    }

    // ================================================================== 长轮询

    @Test
    void eventLongPollWakesUpWhenAnEventArrives() throws Exception {
        Client client = client();
        long started = System.nanoTime();
        MvcResult pending = mockMvc.perform(MockMvcRequestBuilders.post("/v1/pull").with(localIp())
                        .header(HttpHeaders.AUTHORIZATION, adminBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stream\":\"event\",\"wait_ms\":8000}"))
                .andReturn();
        assertThat(pending.getRequest().isAsyncStarted()).isTrue();
        Thread.sleep(300);
        createTask(client, "wake");

        JsonNode envelope = finish(pending);
        assertThat(envelope.path("code").asInt()).isZero();
        assertThat(types(envelope.path("data").path("messages"))).containsExactly("task.changed");
        assertThat(elapsedMs(started)).as("事件一到就返回，不等满 8 秒").isLessThan(5000);
    }

    @Test
    void eventLongPollReturnsAnEmptyBatchOnTimeoutWithTheCursorToContinueFrom() throws Exception {
        long started = System.nanoTime();
        MvcResult pending = mockMvc.perform(MockMvcRequestBuilders.post("/v1/pull").with(localIp())
                        .header(HttpHeaders.AUTHORIZATION, adminBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stream\":\"event\",\"wait_ms\":700}"))
                .andReturn();
        assertThat(pending.getRequest().isAsyncStarted()).isTrue();

        JsonNode envelope = finish(pending);

        assertThat(envelope.path("code").asInt()).isZero();
        JsonNode data = envelope.path("data");
        assertThat(data.path("messages")).isEmpty();
        assertThat(data.path("has_more").asBoolean()).isFalse();
        assertThat(data.path("next_cursor").asText()).as("超时也给出游标，下一条带它续读").isNotBlank();
        assertThat(elapsedMs(started)).isBetween(500L, 4000L);
    }

    // ================================================================== 保留期

    @Test
    void retentionPurgeRemovesOldEventsAndExpiresCursorsThatPointBeforeThem() throws Exception {
        long cut;
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            try (ResultSet rs = statement.executeQuery("SELECT max(id) FROM wx_event_log")) {
                assertThat(rs.next()).isTrue();
                cut = rs.getLong(1);
            }
            assertThat(cut).as("前面几个用例已经落了事件").isPositive();
            // 模拟时间流逝：把截至现在的事件全部改成「8 天前」（保留期 7 天）
            statement.executeUpdate("UPDATE wx_event_log SET created_at = now() - interval '8 days' WHERE id <= " + cut);
        }
        Client client = client();
        createTask(client, "after-cut");                      // 保留期内的新事件（id = cut + 1）

        // 清理前：指向旧事件的游标仍可读
        JsonNode before = pullData(adminBearer, "{\"stream\":\"event\",\"cursor\":\"" + encode(cut - 1) + "\",\"wait_ms\":0}");
        assertThat(before.path("messages")).isNotEmpty();

        new EventRetentionJob(eventLogMapper, properties).purge();

        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT count(*) FROM wx_event_log WHERE id <= " + cut)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong(1)).as("保留期外的事件已删除").isZero();
        }
        JsonNode expired = pull(adminBearer, "{\"stream\":\"event\",\"cursor\":\"" + encode(cut - 1) + "\",\"wait_ms\":0}");
        assertThat(expired.path("code").asInt()).as("游标落在已清理的保留期之前 → 10402").isEqualTo(10402);
        assertThat(expired.path("data").isNull()).isTrue();
        assertThat(expired.path("message").asText()).contains("cursor");
        // 恰好停在保留期内最早一条之前的游标仍有效；不带游标重新开始也照常
        assertThat(pullData(adminBearer, "{\"stream\":\"event\",\"cursor\":\"" + encode(cut) + "\",\"wait_ms\":0}")
                .path("messages")).hasSize(1);
        assertThat(pull(adminBearer, "{\"stream\":\"event\",\"wait_ms\":0}").path("code").asInt()).isZero();
        String freshCursor = tail();
        createTask(client, "after-purge");
        assertThat(types(eventsAfter(freshCursor))).containsExactly("task.changed");
    }

    // ================================================================== 助手

    private static ObjectNode obj(Object... kv) {
        ObjectNode node = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        for (int i = 0; i < kv.length; i += 2) {
            String key = (String) kv[i];
            Object value = kv[i + 1];
            if (value instanceof Raw rawValue) {
                node.set(key, read(rawValue.json()));
            } else if (value instanceof Integer n) {
                node.put(key, n);
            } else if (value instanceof Boolean b) {
                node.put(key, b);
            } else {
                node.put(key, String.valueOf(value));
            }
        }
        return node;
    }

    private static JsonNode read(String json) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 当前末尾游标：之后的断言只看这以后发生的事件。 */
    private String tail() {
        return pullData(adminBearer, "{\"stream\":\"event\",\"wait_ms\":0}").path("next_cursor").asText();
    }

    /** 从某个游标之后把事件全部读完（自动翻页）。 */
    private List<JsonNode> eventsAfter(String cursor) {
        List<JsonNode> out = new ArrayList<>();
        String at = cursor;
        while (true) {
            JsonNode data = pullData(adminBearer, "{\"stream\":\"event\",\"cursor\":\"" + at + "\",\"wait_ms\":0}");
            data.path("messages").forEach(out::add);
            if (!data.path("has_more").asBoolean()) {
                return out;
            }
            at = data.path("next_cursor").asText();
        }
    }

    private static List<String> types(List<JsonNode> events) {
        return events.stream().map(e -> e.path("type").asText()).toList();
    }

    private static List<String> types(JsonNode events) {
        List<String> out = new ArrayList<>();
        events.forEach(e -> out.add(e.path("type").asText()));
        return out;
    }

    private static void assertStrictlyIncreasing(List<Long> values) {
        for (int i = 1; i < values.size(); i++) {
            assertThat(values.get(i)).as("第 %s 个序号严格大于前一个（%s）", i, values).isGreaterThan(values.get(i - 1));
        }
    }

    private static List<String> statuses(List<JsonNode> events, String taskId) {
        return events.stream().filter(e -> taskId.equals(e.path("data").path("task_id").asText()))
                .map(e -> e.path("data").path("status").asText()).toList();
    }

    private static List<Long> seqs(List<JsonNode> events) {
        return events.stream().map(e -> e.path("seq").asLong()).toList();
    }

    private static java.util.Set<String> fieldNames(JsonNode node) {
        java.util.Set<String> names = new java.util.TreeSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String encode(long seq) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(String.valueOf(seq).getBytes(StandardCharsets.UTF_8));
    }

    private static long decode(String cursor) {
        return Long.parseLong(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8));
    }

    private String createTask(Client client, String suffix) {
        return pushData(adminBearer, "task.create", obj("task_type", "PROBE", "account", client.account(),
                "target", NAME_PREFIX + "evtask_" + suffix + "_" + uid())).path("task_id").asText();
    }

    /** 上报一条新消息，返回 message_id。 */
    private String ingest(Client client, String chat, long localId) {
        return pushData(client.bearer(), "message.report",
                report(client.account(), chat, localId, "event", System.currentTimeMillis() / 1000))
                .path("results").get(0).path("message_id").asText();
    }

    /** 只匹配一个会话的订阅条件（各用例互不干扰）。 */
    private static Raw chatFilter(String chat) {
        return new Raw("{\"chats\":[\"" + chat + "\"]}");
    }

    /** 等待异步拉取完成并取最终响应。 */
    private JsonNode finish(MvcResult pending) throws Exception {
        pending.getAsyncResult(15_000);
        return objectMapper.readTree(mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(pending)).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }
}
