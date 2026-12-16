package com.wechat.sync.server.msg;

import com.wechat.sync.server.msg.MessagePrincipal.Kind;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 类型目录完整性：MESSAGE_API_DESIGN §5.2–§5.6 的清单在这里钉死——
 * 类型数、类型名、每个类型的主体 / 幂等策略 / 限流配额，以及下发与通道级保留字。
 * 目录改动（新增 / 改名 / 改策略）必须同步改这份测试与设计文档。
 */
class MessageTypeCatalogTest {

    private static final Pattern NAME = Pattern.compile(MessageType.NAME_PATTERN);

    /** §5.2：上报与任务汇报 9 种（主体 / 幂等 / 每分钟配额）。 */
    private static final List<String[]> CLIENT_TYPES = List.of(
            new String[]{"auth.register", "ANONYMOUS", "STORE", "6"},
            new String[]{"auth.refresh", "CLIENT_REFRESH", "STORE", "120"},
            new String[]{"message.report", "CLIENT", "STORE", "30"},
            new String[]{"relation.report", "CLIENT", "STORE", "6"},
            new String[]{"heartbeat.report", "CLIENT", "NATURAL", "120"},
            new String[]{"blob.put", "CLIENT", "NATURAL", "60"},
            new String[]{"task.report", "CLIENT", "NATURAL", "120"},
            new String[]{"task.renew", "CLIENT", "NATURAL", "120"},
            new String[]{"delivery.report", "CONSUMER", "NATURAL", "120"});

    /** §5.3：管理与查询 44 种（全部 admin、缺省配额；命令存回执，查询不存）。v1.2.1 加投递的 skip / skip_pending / stats。 */
    private static final List<String> ADMIN_TYPES = List.of(
            "account.create", "account.delete", "token.issue", "account.list", "account.get",
            "reg_code.issue", "reg_code.revoke", "reg_code.list",
            "task.create", "task.cancel", "task.reset", "task.list", "task_run.list",
            "schedule.create", "schedule.list", "schedule.get", "schedule.update",
            "consumer.create", "consumer.list", "consumer.delete",
            "subscription.create", "subscription.update", "subscription.delete", "subscription.get",
            "subscription.list", "subscription.preview",
            "delivery.list", "delivery.requeue_dead", "delivery.redeliver",
            "delivery.skip", "delivery.skip_pending", "delivery.stats",
            "chat.list", "message.list", "message.search", "message.get", "contact.list",
            "group_member.list", "attachment.get", "statistic.dedup", "statistic.daily", "ingest_batch.list",
            "status.get", "blob.get");

    @Test
    void catalogHasExactlyTheDesignedFiftyThreeTypes() {
        List<String> expected = new ArrayList<>();
        CLIENT_TYPES.forEach(row -> expected.add(row[0]));
        expected.addAll(ADMIN_TYPES);

        assertThat(MessageType.values()).as("类型总数 9 + 44").hasSize(53);
        assertThat(MessageType.codes()).containsExactlyInAnyOrderElementsOf(expected);
        for (MessageType type : MessageType.values()) {
            assertThat(type.code()).as("类型名 %s 符合 资源.动作 命名", type).matches(NAME);
            assertThat(MessageType.of(type.code())).as("按名可反查").contains(type);
            assertThat(MessageType.of("no_such.type_x")).as("未知类型返回空").isEmpty();
        }
    }

    @Test
    void clientTypesCarryTheDesignedSubjectIdempotencyAndQuota() {
        for (String[] row : CLIENT_TYPES) {
            MessageType type = MessageType.of(row[0]).orElseThrow();
            assertThat(type.allowed()).as("%s 可推送主体", row[0]).containsExactly(Kind.valueOf(row[1]));
            assertThat(type.idempotency().name()).as("%s 幂等策略", row[0]).isEqualTo(row[2]);
            assertThat(type.quotaPerMinute()).as("%s 配额", row[0]).isEqualTo(Integer.parseInt(row[3]));
        }
        assertThat(MessageType.AUTH_REGISTER.category()).isEqualTo(MessageType.Category.COMMAND);
        assertThat(MessageType.HEARTBEAT_REPORT.category()).isEqualTo(MessageType.Category.REPORT);
        assertThat(MessageType.TASK_RENEW.category()).as("续租归命令（不存回执）")
                .isEqualTo(MessageType.Category.COMMAND);
    }

    @Test
    void adminTypesAreAdminOnlyWithIdempotencyFollowingCategoryAndDefaultQuota() {
        for (String code : ADMIN_TYPES) {
            MessageType type = MessageType.of(code).orElseThrow();
            assertThat(type.allowed()).as("%s 仅 admin", code).containsExactly(Kind.ADMIN);
            assertThat(type.quotaPerMinute()).as("%s 缺省配额", code).isEqualTo(120);
            MessageType.Category expected = switch (code) {
                case "account.list", "account.get", "reg_code.list", "task.list", "task_run.list",
                     "schedule.list", "schedule.get", "consumer.list", "subscription.get", "subscription.list",
                     "subscription.preview",
                     "delivery.list", "delivery.stats", "chat.list", "message.list", "message.search", "message.get",
                     "contact.list", "group_member.list", "attachment.get", "statistic.dedup", "statistic.daily",
                     "ingest_batch.list", "status.get", "blob.get" -> MessageType.Category.QUERY;
                default -> MessageType.Category.COMMAND;
            };
            assertThat(type.category()).as("%s 类别", code).isEqualTo(expected);
            // 命令存回执（网络重试安全，一次性凭据可取回）；查询只读无副作用、不存回执——
            // 轮询型查询若存回执，会把 Redis 占满（正是设计 §2.3 要消的那类键）
            assertThat(type.idempotency()).as("%s 幂等策略随类别", code)
                    .isEqualTo(expected == MessageType.Category.QUERY
                            ? MessageType.Idempotency.NATURAL : MessageType.Idempotency.STORE);
        }
    }

    @Test
    void everyQueryTypeSkipsReplyStorage() {
        for (MessageType type : MessageType.values()) {
            if (type.category() == MessageType.Category.QUERY) {
                assertThat(type.idempotency()).as("%s 是查询：不存回执", type.code())
                        .isEqualTo(MessageType.Idempotency.NATURAL);
            }
        }
    }

    @Test
    void allowsFollowsSubjectKind() {
        MessagePrincipal client = new MessagePrincipal(Kind.CLIENT, "wxid_a", "client", java.util.Map.of(), 0);
        MessagePrincipal admin = new MessagePrincipal(Kind.ADMIN, "ops", "admin", java.util.Map.of(), 0);
        MessagePrincipal consumer = new MessagePrincipal(Kind.CONSUMER, "1", null, java.util.Map.of(), 0);
        MessagePrincipal refresh = new MessagePrincipal(Kind.CLIENT_REFRESH, "wxid_a", "refresh",
                java.util.Map.of(), 0);

        assertThat(MessageType.MESSAGE_REPORT.allows(client)).isTrue();
        assertThat(MessageType.MESSAGE_REPORT.allows(admin)).as("admin 进不了上报类").isFalse();
        assertThat(MessageType.MESSAGE_REPORT.allows(refresh)).as("refresh 令牌只能发 auth.refresh").isFalse();
        assertThat(MessageType.STATUS_GET.allows(admin)).isTrue();
        assertThat(MessageType.STATUS_GET.allows(client)).as("client 进不了查询类").isFalse();
        assertThat(MessageType.DELIVERY_REPORT.allows(consumer)).isTrue();
        assertThat(MessageType.DELIVERY_REPORT.allows(client)).isFalse();
        assertThat(MessageType.AUTH_REGISTER.allows(MessagePrincipal.ANONYMOUS)).isTrue();
        assertThat(MessageType.AUTH_REFRESH.allows(refresh)).isTrue();
        assertThat(MessageType.AUTH_REFRESH.allows(client)).as("access 令牌发不了 auth.refresh").isFalse();
        assertThat(MessageType.STATUS_GET.allows(null)).isFalse();
    }

    @Test
    void dispatchAndChannelLevelNamesAreReservedDistinctAndWellFormed() {
        List<String> dispatch = List.of(MessageType.TASK_DISPATCH, MessageType.DELIVERY_DISPATCH,
                MessageType.MESSAGE_CREATED, MessageType.TASK_CHANGED, MessageType.DELIVERY_CHANGED);
        assertThat(dispatch).doesNotHaveDuplicates().allMatch(name -> NAME.matcher(name).matches());
        assertThat(MessageType.codes()).as("下发类型不是请求类型（不能经推送发送）")
                .doesNotContain(dispatch.toArray(new String[0]));

        assertThat(MessageType.PULL).isEqualTo("pull");
        assertThat(MessageType.SESSION_OPEN).isEqualTo("session.open");
        assertThat(MessageType.INVALID).isEqualTo("invalid");
        assertThat(MessageType.of(MessageType.SESSION_OPEN)).as("通道级保留字不进请求目录").isEmpty();
        assertThat(MessageType.of(MessageType.PULL)).isEmpty();
    }

    @Test
    void streamsCarrySubjectLimitsAndQuota() {
        assertThat(MessageStream.of("task")).contains(MessageStream.TASK);
        assertThat(MessageStream.of("delivery")).contains(MessageStream.DELIVERY);
        assertThat(MessageStream.of("event")).contains(MessageStream.EVENT);
        assertThat(MessageStream.of("inbox")).isEmpty();

        assertThat(MessageStream.TASK.defaultLimit()).isEqualTo(1);
        assertThat(MessageStream.TASK.maxLimit()).isEqualTo(10);
        assertThat(MessageStream.TASK.defaultWaitMs()).isZero();
        assertThat(MessageStream.TASK.maxWaitMs()).isEqualTo(30000);
        assertThat(MessageStream.DELIVERY.defaultLimit()).isEqualTo(50);
        assertThat(MessageStream.DELIVERY.maxLimit()).isEqualTo(500);
        assertThat(MessageStream.EVENT.defaultLimit()).isEqualTo(100);
        assertThat(MessageStream.EVENT.maxLimit()).isEqualTo(500);
        assertThat(MessageStream.EVENT.defaultWaitMs()).isEqualTo(25000);
        assertThat(MessageStream.EVENT.maxWaitMs()).isEqualTo(30000);

        assertThat(MessageStream.DELIVERY.quotaPerMinute()).isEqualTo(600);
        assertThat(MessageStream.TASK.quotaPerMinute()).isEqualTo(120);
        assertThat(MessageStream.EVENT.quotaPerMinute()).isEqualTo(120);

        MessagePrincipal client = new MessagePrincipal(Kind.CLIENT, "wxid_a", "client", java.util.Map.of(), 0);
        MessagePrincipal admin = new MessagePrincipal(Kind.ADMIN, "ops", "admin", java.util.Map.of(), 0);
        MessagePrincipal consumer = new MessagePrincipal(Kind.CONSUMER, "1", null, java.util.Map.of(), 0);
        assertThat(MessageStream.TASK.allows(client)).isTrue();
        assertThat(MessageStream.DELIVERY.allows(client)).isFalse();
        assertThat(MessageStream.DELIVERY.allows(consumer)).isTrue();
        assertThat(MessageStream.TASK.allows(consumer)).isFalse();
        assertThat(MessageStream.EVENT.allows(admin)).isTrue();
        assertThat(MessageStream.EVENT.allows(client)).isFalse();
    }
}
