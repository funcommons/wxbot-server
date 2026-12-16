package com.wechat.sync.server.msg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wechat.sync.server.account.dto.AccountVO;
import com.wechat.sync.server.common.PageVO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.sql.Connection;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 账号在线 / 接单观测与账号来源筛选的真库端到端证据（全部走真实消息接口）。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountRuntimeIntegrationTest extends MessageIntegrationSupport {

    @BeforeEach
    void cleanBefore() throws Exception {
        purge();
    }

    @AfterAll
    void cleanAfter() throws Exception {
        purge();
    }

    @Test
    void heartbeatAndEmptyTaskPullDrivePresenceButRefreshDoesNot() throws Exception {
        Client a = client();
        Client never = client();
        assertThat(accountService.detail(a.account()).presence()).isEqualTo("NEVER");

        pushData(a.bearer(), "heartbeat.report", "{\"account\":\"" + a.account()
                + "\",\"hostname\":\"msgit-host\",\"client_version\":\"it\",\"wechat_version\":\"demo\","
                + "\"db_size_bytes\":4096,\"db_ok\":true,\"task_mode\":\"hybrid\","
                + "\"task_types\":[\"SEND_MESSAGE\",\"PROBE\"],\"heartbeat_interval_seconds\":15}");
        AccountVO beforePull = accountService.detail(a.account());
        assertThat(beforePull.online()).isTrue();
        assertThat(beforePull.taskState()).as("只声明能力、尚未拉任务 = IDLE，不谎报 READY").isEqualTo("IDLE");
        assertThat(beforePull.dbOk()).isTrue();
        assertThat(beforePull.taskTypes()).containsExactly("PROBE", "SEND_MESSAGE");

        pullData(a.bearer(), "{\"stream\":\"task\",\"wait_ms\":0,"
                + "\"filter\":{\"task_types\":[\"SEND_MESSAGE\",\"PROBE\"]}}");
        AccountVO ready = accountService.detail(a.account());
        assertThat(ready.taskState()).isEqualTo("READY");
        assertThat(ready.acceptingTasks()).isTrue();
        assertThat(ready.lastTaskPollAt()).isNotNull();
        assertThat(ready.lastTaskClaimAt()).as("空拉取不伪造领取历史").isNull();

        assertThat(accountService.list(1, 200, null, true, null).list())
                .extracting(AccountVO::account).contains(a.account()).doesNotContain(never.account());
        assertThat(accountService.list(1, 200, null, null, true).list())
                .extracting(AccountVO::account).contains(a.account()).doesNotContain(never.account());
        assertThat(accountService.list(1, 200, a.account(), null, null).list())
                .extracting(AccountVO::account).contains(a.account()).doesNotContain(never.account());

        // 显式 task_types=[] 是「无能力」，即使仍有任务拉取也不能被 READY 筛选收录。
        Client noCapability = client();
        pushData(noCapability.bearer(), "heartbeat.report", "{\"account\":\"" + noCapability.account()
                + "\",\"task_mode\":\"on\",\"task_types\":[]}");
        pullData(noCapability.bearer(), "{\"stream\":\"task\",\"wait_ms\":0}");
        AccountVO emptyCapability = accountService.detail(noCapability.account());
        assertThat(emptyCapability.taskTypesDeclared()).isTrue();
        assertThat(emptyCapability.taskTypes()).isEmpty();
        assertThat(emptyCapability.taskState()).isEqualTo("IDLE");
        assertThat(emptyCapability.acceptingTasks()).isFalse();
        assertThat(accountService.list(1, 200, null, null, true).list())
                .extracting(AccountVO::account).contains(a.account()).doesNotContain(noCapability.account());
        assertThat(accountService.list(1, 200, null, null, false).list())
                .extracting(AccountVO::account).contains(noCapability.account());

        // refresh 只换凭据：不落 last_seen_at，也不改变既有在线证据。
        OffsetDateTime lastSeen = ready.lastSeenAt();
        JsonNode rotated = pushData(bearer(a.refreshToken()), "auth.refresh",
                "{\"refresh_token\":\"" + a.refreshToken() + "\"}");
        assertThat(rotated.path("access_token").asText()).isNotBlank();
        assertThat(accountService.detail(a.account()).lastSeenAt()).isEqualTo(lastSeen);

        // 不等 90 秒：只把本测试账号的联系时刻拨到窗口外，验证在线与接单一起失效。
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE wx_account SET last_seen_at=now()-interval '120 seconds',"
                    + "last_task_poll_at=now()-interval '120 seconds' WHERE account='" + a.account() + "'");
        }
        AccountVO offline = accountService.detail(a.account());
        assertThat(offline.presence()).isEqualTo("OFFLINE");
        assertThat(offline.taskState()).isEqualTo("OFFLINE");
        assertThat(accountService.list(1, 200, null, null, false).list())
                .extracting(AccountVO::account).contains(a.account(), never.account());
    }

    @Test
    void messageListAndSearchFilterBySourceWithoutBreakingCrossAccountDedup() throws Exception {
        Client a = client();
        Client b = client();
        String admin = bearer(admin());
        String chatA = chat();
        String chatB = chat();
        long now = System.currentTimeMillis() / 1000;
        pushData(a.bearer(), "message.report", report(a.account(), chatA, 1, "account source case", now));
        pushData(b.bearer(), "message.report", report(b.account(), chatB, 1, "account source case", now));

        JsonNode onlyA = pushData(admin, "message.search", "{\"q\":\"account source case\",\"account\":\""
                + a.account() + "\",\"limit\":50}");
        assertThat(onlyA.path("list")).extracting(n -> n.path("chat_username").asText()).containsExactly(chatA);
        JsonNode wrongSource = pushOne(admin, "message.list", "{\"chat_username\":\"" + chatB
                + "\",\"account\":\"" + a.account() + "\"}");
        assertThat(wrongSource.path("code").asInt()).as("全局存在但 A 未见过该会话 → 10400").isEqualTo(10400);

        // 两个账号看到同一条群消息：固定 sender/time/body/hash，使 dedup_key 相同，只多一条来源关系。
        String sharedChat = chat() + "@chatroom";
        ObjectNode first = sharedReport(a.account(), sharedChat, now + 60);
        ObjectNode second = sharedReport(b.account(), sharedChat, now + 60);
        pushData(a.bearer(), "message.report", first.toString());
        pushData(b.bearer(), "message.report", second.toString());

        JsonNode listA = pushData(admin, "message.list", "{\"chat_username\":\"" + sharedChat
                + "\",\"account\":\"" + a.account() + "\"}");
        JsonNode listB = pushData(admin, "message.list", "{\"chat_username\":\"" + sharedChat
                + "\",\"account\":\"" + b.account() + "\"}");
        assertThat(listA.path("list")).hasSize(1);
        assertThat(listB.path("list")).hasSize(1);
        assertThat(listA.path("list").get(0).path("id").asText())
                .isEqualTo(listB.path("list").get(0).path("id").asText());
        assertThat(listA.path("list").get(0).path("sources"))
                .extracting(n -> n.path("account").asText()).containsExactlyInAnyOrder(a.account(), b.account());
    }

    @Test
    void subscriptionsDeliveriesAndStatsUseTheSameAccountScope() throws Exception {
        Client a = client();
        Client b = client();
        String admin = bearer(admin());
        String consumerId = pushData(admin, "consumer.create", "{\"name\":\"msgit_account_scope\","
                + "\"enable_poll\":true,\"enable_webhook\":false}").path("id").asText();
        String global = subscription(admin, consumerId, "msgit_scope_global", "{}");
        String onlyA = subscription(admin, consumerId, "msgit_scope_a", "{\"accounts\":[\"" + a.account() + "\"]}");
        String onlyB = subscription(admin, consumerId, "msgit_scope_b", "{\"accounts\":[\"" + b.account() + "\"]}");
        matcher.refresh();

        JsonNode forA = pushData(admin, "subscription.list", "{\"consumer_id\":\"" + consumerId
                + "\",\"account\":\"" + a.account() + "\",\"page_size\":200}");
        assertThat(forA.path("list")).extracting(n -> n.path("id").asText())
                .contains(global, onlyA).doesNotContain(onlyB);
        JsonNode forB = pushData(admin, "subscription.list", "{\"consumer_id\":\"" + consumerId
                + "\",\"account\":\"" + b.account() + "\",\"page_size\":200}");
        assertThat(forB.path("list")).extracting(n -> n.path("id").asText())
                .contains(global, onlyB).doesNotContain(onlyA);

        String deliveryChat = chat();
        pushData(a.bearer(), "message.report", report(a.account(), deliveryChat, 7,
                "delivery account scope", System.currentTimeMillis() / 1000));
        JsonNode deliveriesA = pushData(admin, "delivery.list", "{\"consumer_id\":\"" + consumerId
                + "\",\"account\":\"" + a.account() + "\",\"page_size\":200}");
        assertThat(deliveriesA.path("list")).hasSize(2);
        assertThat(deliveriesA.path("list")).extracting(n -> n.path("subscription_id").asText())
                .containsExactlyInAnyOrder(global, onlyA);
        assertThat(deliveriesA.path("list")).allSatisfy(n ->
                assertThat(n.path("source_accounts")).extracting(JsonNode::asText).containsExactly(a.account()));

        JsonNode deliveriesB = pushData(admin, "delivery.list", "{\"consumer_id\":\"" + consumerId
                + "\",\"account\":\"" + b.account() + "\",\"page_size\":200}");
        assertThat(deliveriesB.path("list")).isEmpty();
        assertThat(pushData(admin, "delivery.stats", "{\"consumer_id\":\"" + consumerId
                + "\",\"account\":\"" + a.account() + "\"}").path("totals").path("pending").asLong()).isEqualTo(2);
        JsonNode statsB = pushData(admin, "delivery.stats", "{\"consumer_id\":\"" + consumerId
                + "\",\"account\":\"" + b.account() + "\"}");
        assertThat(statsB.path("totals").path("pending").asLong()).isZero();
        assertThat(statsB.path("subscriptions")).extracting(n -> n.path("subscription_id").asText())
                .as("全局订阅仍对 B 生效，所以保留一行补零").contains(global);

        // B 专属订阅先入队；同一去重消息随后追加 A 来源。账号 A 的列表、总计、订阅行都必须排除它，
        // 但这条消息自己的全局订阅仍对 A 生效，且事件/列表可以看到两个来源。
        String overlapChat = chat();
        long overlapTime = System.currentTimeMillis() / 1000 + 120;
        pushData(b.bearer(), "message.report", sharedReport(b.account(), overlapChat, overlapTime).toString());
        pushData(a.bearer(), "message.report", sharedReport(a.account(), overlapChat, overlapTime).toString());
        JsonNode overlapForA = pushData(admin, "delivery.list", "{\"consumer_id\":\"" + consumerId
                + "\",\"account\":\"" + a.account() + "\",\"page_size\":200}");
        assertThat(overlapForA.path("list")).hasSize(3);
        assertThat(overlapForA.path("list")).filteredOn(n -> n.path("message").path("chat_username").asText()
                        .equals(overlapChat))
                .singleElement().satisfies(n -> {
                    assertThat(n.path("subscription_id").asText()).isEqualTo(global);
                    assertThat(n.path("source_accounts")).extracting(JsonNode::asText)
                            .containsExactlyInAnyOrder(a.account(), b.account());
                });
        JsonNode statsA = pushData(admin, "delivery.stats", "{\"consumer_id\":\"" + consumerId
                + "\",\"account\":\"" + a.account() + "\"}");
        assertThat(statsA.path("totals").path("pending").asLong()).isEqualTo(3);
        assertThat(statsA.path("subscriptions")).extracting(n -> n.path("subscription_id").asText())
                .contains(global, onlyA).doesNotContain(onlyB);
        assertThat(statsA.path("subscriptions")).filteredOn(n -> n.path("subscription_id").asText().equals(global))
                .singleElement().satisfies(n -> assertThat(n.path("pending").asLong()).isEqualTo(2));
        long rowTotal = 0;
        for (JsonNode row : statsA.path("subscriptions")) {
            rowTotal += row.path("pending").asLong();
        }
        assertThat(rowTotal).isEqualTo(statsA.path("totals").path("pending").asLong());
    }

    private String subscription(String admin, String consumerId, String name, String filter) {
        ObjectNode data = objectMapper.createObjectNode();
        data.put("consumer_id", consumerId);
        data.put("name", name);
        data.put("delivery_mode", "POLL");
        data.set("filter", readTree(filter));
        return pushData(admin, "subscription.create", data).path("subscription").path("id").asText();
    }

    private ObjectNode sharedReport(String account, String sharedChat, long createTime) throws Exception {
        ObjectNode root = (ObjectNode) readTree(report(account, sharedChat, 9, "shared source observation", createTime));
        ObjectNode message = (ObjectNode) root.path("chats").get(0).path("messages").get(0);
        message.put("sender_username", "wxid_msgit_shared_sender");
        return root;
    }

    private JsonNode readTree(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
