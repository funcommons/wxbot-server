package com.wechat.sync.server.msg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 管理类 41 种消息类型的契约测试。全部经消息接口（{@code POST /v1/push} / {@code POST /v1/pull}）走通，
 * 不依赖任何别的入口——旧 REST 端点已于 2026-12-03 拆除。
 *
 * <p>三层断言：
 * <ol>
 *   <li><b>业务</b>：写路径的结果能读回来。建了什么、改了什么，逐字段断言（读己之写），不靠「与另一个
 *       入口的回执相同」来间接证明；</li>
 *   <li><b>回执形状</b>：每种类型的 {@code data} 骨架（键集合、值类型、数组首元素的结构）与
 *       {@code admin-reply-shapes.json} 逐项相同——防止重构时字段被悄悄改名、丢失或换了类型；</li>
 *   <li><b>错误矩阵</b>：{@code admin-error-matrix.json} 里的非法入参，回执的 {@code code / message / error[]}
 *       与落盘的期望逐字相同。</li>
 * </ol>
 *
 * <p>两份契约的来历：拆除旧端点之前，当时还在的 {@code MessageAdminParityTest} 用同一套入参证明了旧端点与消息接口
 * 的回执逐项相同；本类在那次构建上用 {@code -Dwx.contract.record=true} 录下消息接口自己的回执，
 * 作为之后的对照物（那个对拍测试随旧端点一起删除）。录制与比对走同一段代码（差别只有这一个开关），夹具里的随机段（uid）与自增 id
 * 在录制和比对前都归一成占位符。
 *
 * <p><b>重录记录（2026-12-03，拆除旧端点后的第一次）</b>：39 种回执形状的类型集合不变，81 行错误矩阵逐行不变
 * （拆除前后的回执码 / 文案 / error[] 完全相同）。形状只有 5 个叶子变化：{@code account.get} /
 * {@code account.list} / {@code status.get.accounts} 的 {@code last_sync_at} 由恒空（"null"）改为有值（"s"）；
 * {@code account.get} 的 {@code hostname} / {@code last_seen_at} 由 "null" 变 "s" 是因为用例里新发了一次心跳。
 *
 * <p>要改契约（有意新增 / 改名 / 删除字段，或调整错误码与文案）：先改代码与第 1 层的业务断言，
 * 再在本类上带 {@code -Dwx.contract.record=true} 跑一遍重录两份 JSON，diff 里逐条核对后一并提交。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MessageAdminContractTest extends MessageIntegrationSupport {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** 值是任意 JSON 对象的字段（库内 JSONB 原样出参）：里面的键是调用方的数据，形状契约只管「是个对象」。 */
    private static final Set<String> FREE_FORM = Set.of("payload", "result");
    private static final boolean RECORD = Boolean.getBoolean("wx.contract.record");
    private static final Path GOLDEN_DIR = Path.of("src", "test", "resources", "msg");
    private static final String SHAPES_FILE = "admin-reply-shapes.json";
    private static final String MATRIX_FILE = "admin-error-matrix.json";

    /** 错误矩阵的一行：消息类型 + 消息 data（期望在 JSON 里，按行序对应）。 */
    private record Err(String type, ObjectNode data) {
    }

    // ------------------------------------------------------------------ 夹具
    // 所有名字都带同一个 run（12 位随机段）：录制件里的随机段统一归一成 <UID>
    private String run;
    private String adminBearer;
    private String wxid;
    private String acc;
    private Client client;
    private String chat;
    private String group;
    private String contact;
    private String consumerName;
    private String subName;
    private String label;
    private String scheduleTarget;
    private String regCodeId;
    /** 夹具账号的「最近同步时间」（Order 1 记下，Order 6 核对 status.get 与 account.get 同值）。 */
    private String lastSyncAt;
    private long cancelTask;
    private long okTask;
    private long deadTask;
    private long scheduleId;
    private long consumerId;
    private String subId;
    private String pollToken;
    /** 编辑订阅那段用的另一个账号：改完条件后的消息由它上报，夹具账号名下不多出会话（后面的会话列表断言不受影响）。 */
    private String editorAccount;
    private Client editor;

    /** 夹具里的自增 / 雪花 id → 占位符（长的先替换，避免短 id 吃掉长 id 的一段）。 */
    private final Map<String, String> idTokens =
            new TreeMap<>(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));

    // ------------------------------------------------------------------ 契约
    /** 回执形状：类型 → 骨架（录制时逐类收集）；{@link #shapedTypes} 两种模式都记，供覆盖率自检。 */
    private final Map<String, JsonNode> shapes = new TreeMap<>();
    private final Set<String> shapedTypes = new TreeSet<>();
    /** 错误矩阵的期望（录制时按行序收集）。 */
    private final List<ObjectNode> matrixGolden = new ArrayList<>();
    private JsonNode goldenShapes;
    private JsonNode goldenMatrix;
    /** 本类经消息接口发过的管理类类型（覆盖率自检用）。 */
    private final Set<String> exercisedTypes = new TreeSet<>();

    @BeforeAll
    void buildFixture() throws Exception {
        purge();
        if (!RECORD) {
            goldenShapes = read(Files.readString(GOLDEN_DIR.resolve(SHAPES_FILE), StandardCharsets.UTF_8));
            goldenMatrix = read(Files.readString(GOLDEN_DIR.resolve(MATRIX_FILE), StandardCharsets.UTF_8));
        }
        run = uid();
        adminBearer = bearer(admin());
        wxid = "wxid_" + run;
        acc = ACC_PREFIX + "c_" + run;
        chat = NAME_PREFIX + "chat_" + run;
        group = NAME_PREFIX + "group_" + run;
        contact = NAME_PREFIX + "contact_" + run;
        consumerName = NAME_PREFIX + "cons_" + run;
        subName = NAME_PREFIX + "sub_" + run;
        label = NAME_PREFIX + "label_" + run;
        scheduleTarget = NAME_PREFIX + "sched_" + run;

        // ---- 账号 + 它的 client 令牌（后面的上报与任务汇报用）
        ok(newer("account.create", obj("account", acc, "wxid", wxid)));
        client = client(acc);

        // ---- 注册码
        JsonNode regCode = ok(newer("reg_code.issue", obj("label", label)));
        assertThat(regCode.path("code").asText()).as("明文注册码只在签发回执里出现").startsWith("wxreg_").isNotBlank();
        regCodeId = regCode.path("id").asText();
        idToken("reg", regCodeId);

        // ---- 任务：三个——待取消 / 认领后成功 / 认领后失败入死信
        cancelTask = createTask("cancel");
        okTask = createTask("ok");
        deadTask = createTask("dead");

        // ---- 计划（关闭状态：不产生任何实际派发）
        scheduleId = ok(newer("schedule.create", scheduleBody())).path("task_schedule_id").asLong();
        idToken("schedule", String.valueOf(scheduleId));

        // ---- 消费者 / 订阅（订阅建在上报之前：上报的那条消息要进它的投递队列）
        JsonNode consumer = ok(newer("consumer.create",
                obj("name", consumerName, "enable_poll", true, "enable_webhook", false, "remark", "contract")));
        consumerId = consumer.path("id").asLong();
        idToken("consumer", String.valueOf(consumerId));
        pollToken = consumer.path("poll_token").asText();
        assertThat(pollToken).isNotBlank();
        assertThat(consumer.path("webhook_secret").isNull()).as("没启用 webhook 就没有这把凭据").isTrue();

        JsonNode subscription = ok(newer("subscription.create", subscriptionBody(consumerId)));
        subId = subscription.path("subscription").path("id").asText();
        idToken("sub", subId);
        // 匹配器靠快照认订阅（线上由调度器每 30 秒刷新；测试关了调度）：手动刷一次，下面的上报才会入队
        matcher.refresh();
        assertThat(matcher.snapshotSize()).as("新建的订阅进了匹配器快照").isGreaterThanOrEqualTo(1);

        // ---- 数据：关系层 + 一条消息
        JsonNode relations = pushOne(client.bearer(), "relation.report", relations());
        assertThat(relations.path("code").asInt()).as("relation.report: %s", relations).isZero();
        assertThat(relations.path("data").path("upserted").path("contacts").asInt()).isEqualTo(1);
        assertThat(relations.path("data").path("upserted").path("groups").asInt()).isEqualTo(1);
        assertThat(relations.path("data").path("upserted").path("group_members").asInt()).isEqualTo(2);
        JsonNode report = pushOne(client.bearer(), "message.report",
                report(acc, chat, localId(), "contract message", System.currentTimeMillis() / 1000));
        assertThat(report.path("code").asInt()).as("message.report: %s", report).isZero();
        JsonNode result = report.path("data").path("results").get(0);
        assertThat(result.path("action").asText()).isEqualTo("inserted");
        idToken("message", result.path("message_id").asText());
    }

    @AfterAll
    void cleanup() throws Exception {
        if (RECORD) {
            write(SHAPES_FILE, shapes);
            write(MATRIX_FILE, matrixGolden);
            System.out.println("[contract] 已录制 " + shapes.size() + " 种回执形状、" + matrixGolden.size()
                    + " 行错误矩阵 → " + GOLDEN_DIR.toAbsolutePath());
        }
        purge();
    }

    // ================================================================== 账号与令牌

    @Test
    @Order(1)
    void accountAndTokenTypes() {
        JsonNode got = ok(newer("account.get", obj("account", acc)));
        assertThat(got.path("account").asText()).isEqualTo(acc);
        assertThat(got.path("wxid").asText()).isEqualTo(wxid);
        assertThat(got.path("id").asText()).matches("[0-9]+");

        // 最近同步时间取自游标镜像（wx_sync_cursor）：夹具里上报过一条消息，这里就得有值——
        // wx_account.last_sync_at 那一列从建表起就没有写入方，2026-12-03 与 wxbot-helper 联调时暴露的缺口
        assertThat(got.path("last_sync_at").asText()).as("上报过消息的账号：last_sync_at 非空").isNotBlank();
        assertThat(got.path("last_sync_at").asText()).as("UTC，微秒精度").endsWith("Z");
        lastSyncAt = got.path("last_sync_at").asText();
        assertThat(got.path("last_seen_at").isNull() || got.path("last_seen_at").isMissingNode())
                .as("还没发过心跳：last_seen_at 为空").isTrue();

        // 心跳只刷新活性（last_seen_at），不推进「最近同步时间」（那是消息落库的时间）
        JsonNode beat = pushOne(client.bearer(), "heartbeat.report",
                obj("account", acc, "hostname", "contract-host").toString());
        assertThat(beat.path("code").asInt()).as("heartbeat.report: %s", beat).isZero();
        JsonNode afterBeat = ok(newer("account.get", obj("account", acc)));
        assertThat(afterBeat.path("last_seen_at").asText()).as("心跳刷新 last_seen_at").isNotBlank();
        assertThat(afterBeat.path("last_sync_at").asText())
                .as("只有心跳、没有消息落库：last_sync_at 不动").isEqualTo(lastSyncAt);

        JsonNode defaults = ok(newer("account.list", null));
        assertThat(defaults.path("page").asInt()).as("缺省页码").isEqualTo(1);
        assertThat(defaults.path("page_size").asInt()).as("缺省页大小").isEqualTo(20);
        JsonNode all = ok(newer("account.list", obj("page_size", 500)));
        assertThat(all.path("page_size").asInt()).as("页大小钳到上限 200").isEqualTo(200);
        assertThat(rowsWhere(all.path("list"), "account", acc)).as("刚建的账号在列表里").hasSize(1);
        JsonNode sized = ok(newer("account.list", obj("page", 1, "page_size", 2)));
        assertThat(sized.path("page").asInt()).isEqualTo(1);
        assertThat(sized.path("page_size").asInt()).isEqualTo(2);
        assertThat(sized.path("list").size()).isLessThanOrEqualTo(2);
        assertThat(sized.path("has_more").asBoolean()).isEqualTo(sized.path("total").asLong() > 2);
        JsonNode numeric = ok(newer("account.list", obj("page", "1", "page_size", "3")));
        assertThat(numeric.path("page").asInt()).as("数值字符串的页码").isEqualTo(1);
        assertThat(numeric.path("page_size").asInt()).isEqualTo(3);
        assertThat(numeric.path("total").asLong()).isEqualTo(sized.path("total").asLong());

        // 签发令牌：签发会顶掉该账号既有令牌，所以用一次性账号
        String tokenAccount = ACC_PREFIX + "tk_" + run;
        ok(newer("account.create", obj("account", tokenAccount, "wxid", wxid)));
        JsonNode fresh = ok(newer("account.get", obj("account", tokenAccount)));
        assertThat(fresh.path("last_sync_at").isNull() || fresh.path("last_sync_at").isMissingNode())
                .as("只建号、没有任何游标：last_sync_at 为空").isTrue();
        JsonNode issued = ok(newer("token.issue", obj("account", tokenAccount, "ttl_seconds", 3600)));
        assertThat(fieldNames(issued)).as("签发回执只有这三个键")
                .containsExactly("access_token", "expires_at", "refresh_token");
        assertThat(issued.path("access_token").asText()).isNotBlank();
        assertThat(issued.path("refresh_token").asText()).isNotBlank();
        assertThat(issued.path("expires_at").asText()).isNotBlank();
        String firstToken = issued.path("access_token").asText();
        JsonNode pull = pull(bearer(firstToken), "{\"stream\":\"task\",\"limit\":1}");
        assertThat(pull.path("code").asInt(-1)).as("签出来的令牌当 client 令牌用得了：%s", pull).isZero();
        assertThat(pull.path("data").path("messages").isArray()).isTrue();

        JsonNode reissued = ok(newer("token.issue", obj("account", tokenAccount)));      // 缺省 TTL：没有请求体字段
        assertThat(reissued.path("access_token").asText()).isNotEqualTo(firstToken);
        assertThat(pull(bearer(firstToken), "{\"stream\":\"task\",\"limit\":1}").path("code").asInt())
                .as("重新签发后旧令牌即时失效").isNotZero();

        // 注销
        String gone = ACC_PREFIX + "gone_" + run;
        ok(newer("account.create", obj("account", gone, "wxid", wxid)));
        assertThat(ok(newer("account.delete", obj("account", gone))).isObject()).as("无返回值的写操作回 {}").isTrue();
        JsonNode afterDelete = newer("account.get", obj("account", gone));
        assertThat(afterDelete.path("code").asInt()).as("注销后再查：%s", afterDelete).isEqualTo(10400);
        assertThat(afterDelete.path("data").isNull() || afterDelete.path("data").isMissingNode())
                .as("失败时 data=null").isTrue();
    }

    // ================================================================== 注册码

    @Test
    @Order(2)
    void regCodeTypes() {
        JsonNode row = regCodeRow();
        assertThat(row.path("label").asText()).isEqualTo(label);
        assertThat(row.has("code")).as("列表不回明文").isFalse();
        assertThat(row.path("is_deleted").asInt()).isZero();

        assertThat(ok(newer("reg_code.revoke", obj("reg_code_id", Long.parseLong(regCodeId)))).isObject()).isTrue();
        assertThat(ok(newer("reg_code.revoke", obj("reg_code_id", Long.parseLong(regCodeId)))).isObject())
                .as("已吊销再吊销：幂等成功").isTrue();
        assertThat(regCodeRow().path("is_deleted").asInt()).as("吊销后列表里标记为已作废").isEqualTo(1);

        // 预绑定账号 + 有效期
        JsonNode bound = ok(newer("reg_code.issue", obj("label", label, "account", acc, "expires_hours", 48)));
        assertThat(fieldNames(bound)).containsExactly("code", "expires_at", "id");
        assertThat(bound.path("code").asText()).startsWith("wxreg_");
        JsonNode boundRow = rowOf(ok(newer("reg_code.list", obj("page", 1, "page_size", 100))).path("list"),
                "id", bound.path("id").asText());
        assertThat(boundRow.path("pre_bound_account").asText()).isEqualTo(acc);
        assertThat(boundRow.path("is_deleted").asInt()).isZero();
    }

    // ================================================================== 任务

    @Test
    @Order(3)
    void taskTypes() {
        // 建任务：payload 进来时是对象（归一化 7），回执是 {task_id}（归一化 2）
        JsonNode created = newer("task.create", obj("task_type", "PROBE", "account", acc,
                "target", NAME_PREFIX + "extra_" + run, "priority", 7, "max_attempts", 3,
                "payload", raw("{\"note\":\"p\",\"nested\":[1,2]}")));
        assertThat(created.path("code").asInt()).as("task.create: %s", created).isZero();
        assertThat(fieldNames(created.path("data"))).containsExactly("task_id");
        assertThat(created.path("data").path("task_id").asText()).matches("[0-9]+");
        long extra = created.path("data").path("task_id").asLong();
        idToken("task_extra", String.valueOf(extra));

        JsonNode tasks = ok(newer("task.list", obj("page", 1, "page_size", 50, "account", acc)));
        assertThat(tasks.path("total").asInt()).as("四个任务都在").isEqualTo(4);
        JsonNode extraRow = rowOf(tasks.path("list"), "id", String.valueOf(extra));
        assertThat(extraRow.path("task_type").asText()).isEqualTo("PROBE");
        assertThat(extraRow.path("priority").asInt()).isEqualTo(7);
        assertThat(extraRow.path("max_attempts").asInt()).isEqualTo(3);
        assertThat(extraRow.path("payload").path("note").asText()).as("payload 在回执里是对象").isEqualTo("p");
        assertThat(extraRow.path("status").asText()).isEqualTo("PENDING");
        assertThat(ok(newer("task.list", obj("account", acc, "status", "PENDING", "page_size", 50)))
                .path("total").asInt()).isEqualTo(4);
        assertThat(ok(newer("task.list", obj("account", acc, "status", "SUCCEEDED", "page_size", 50)))
                .path("total").asInt()).isZero();

        // 取消：PENDING 可取消
        assertThat(ok(newer("task.cancel", obj("task_id", cancelTask))).isObject()).isTrue();
        JsonNode cancelled = ok(newer("task.list", obj("account", acc, "status", "CANCELLED", "page_size", 50)));
        assertThat(cancelled.path("total").asInt()).isEqualTo(1);
        assertThat(rowOf(cancelled.path("list"), "id", String.valueOf(cancelTask))).isNotNull();

        // 认领：走 task 流，每个任务一条下发消息
        JsonNode claimed = pullMessages(client.bearer(), "{\"stream\":\"task\",\"limit\":10}");
        assertThat(claimed).as("ok / dead / extra 三个").hasSize(3);
        for (JsonNode dispatch : claimed) {
            assertThat(dispatch.path("v").asInt()).isEqualTo(1);
            assertThat(dispatch.path("type").asText()).isEqualTo(MessageType.TASK_DISPATCH);
            assertThat(dispatch.path("mid").asText()).isNotBlank();
            assertThat(dispatch.path("data").path("payload").isObject()).as("下发里 payload 是对象").isTrue();
            assertThat(dispatch.path("data").path("attempts").asInt()).isEqualTo(1);
        }
        JsonNode okClaim = claimed.get(indexOfDispatch(claimed, okTask)).path("data");
        JsonNode deadClaim = claimed.get(indexOfDispatch(claimed, deadTask)).path("data");
        String okLease = okClaim.path("lease_id").asText();
        String deadLease = deadClaim.path("lease_id").asText();
        assertThat(okLease).isNotBlank();
        assertThat(deadLease).isNotBlank().isNotEqualTo(okLease);
        assertThat(rowOf(taskRows(), okTask).path("status").asText()).as("认领后是 DISPATCHED").isEqualTo("DISPATCHED");

        // 续租 / 成功 / 失败
        JsonNode renewed = ok(asClient("task.renew", obj("task_id", okTask, "lease_id", okLease)));
        assertThat(fieldNames(renewed)).containsExactly("error", "replayed", "result", "task_status");
        assertThat(renewed.path("replayed").asBoolean()).isFalse();
        assertThat(renewed.path("task_status").asText()).isEqualTo("RUNNING");
        String resultJson = "{\"sent\":true,\"count\":2}";
        JsonNode completed = ok(asClient("task.report", obj("task_id", okTask, "lease_id", okLease,
                "outcome", "succeeded", "result", raw(resultJson))));
        assertThat(completed.path("replayed").asBoolean()).isFalse();
        assertThat(completed.path("task_status").asText()).isEqualTo("SUCCEEDED");
        assertThat(completed.path("result")).as("result 在回执里是对象").isEqualTo(read(resultJson));
        JsonNode failed = ok(asClient("task.report", obj("task_id", deadTask, "lease_id", deadLease,
                "outcome", "failed", "error", "boom", "retryable", false)));
        assertThat(failed.path("replayed").asBoolean()).isFalse();
        assertThat(failed.path("task_status").asText()).as("不可重试 → DEAD").isEqualTo("DEAD");
        assertThat(failed.path("error").asText()).isEqualTo("boom");
        // 同 lease 重放：幂等成功，结果不变
        JsonNode replayed = ok(asClient("task.report", obj("task_id", okTask, "lease_id", okLease,
                "outcome", "succeeded", "result", raw(resultJson))));
        assertThat(replayed.path("replayed").asBoolean()).as("同 lease 的终态重放").isTrue();
        assertThat(replayed.path("task_status").asText()).isEqualTo("SUCCEEDED");
        assertThat(replayed.path("result")).isEqualTo(read(resultJson));
        // 异 lease 的迟到回报：10603
        assertThat(asClient("task.renew", obj("task_id", okTask, "lease_id", "stale")).path("code").asInt())
                .as("租约失效").isEqualTo(10603);

        // 列表回读
        JsonNode okRow = rowOf(taskRows(), okTask);
        assertThat(okRow.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(okRow.path("attempts").asInt()).isEqualTo(1);
        assertThat(okRow.path("result").path("count").asInt()).as("result 在列表里也是对象").isEqualTo(2);
        JsonNode deadRow = rowOf(taskRows(), deadTask);
        assertThat(deadRow.path("status").asText()).isEqualTo("DEAD");
        assertThat(deadRow.path("last_error").asText()).isEqualTo("boom");

        // 执行历史
        assertThat(ok(newer("task_run.list", obj("page", 1, "page_size", 50, "account", acc)))
                .path("total").asInt()).as("每个认领过的任务一条运行记录").isEqualTo(3);
        JsonNode deadRuns = ok(newer("task_run.list", obj("task_id", deadTask, "page_size", 50)));
        assertThat(deadRuns.path("total").asInt()).isEqualTo(1);
        assertThat(deadRuns.path("list").get(0).path("outcome").asText()).isEqualTo("FAILED");
        assertThat(deadRuns.path("list").get(0).path("attempt_no").asInt()).isEqualTo(1);
        assertThat(deadRuns.path("list").get(0).path("error").asText()).isEqualTo("boom");

        // 重置：DEAD → PENDING（attempts 归零、清租约）
        assertThat(ok(newer("task.reset", obj("task_id", deadTask))).isObject()).isTrue();
        deadRow = rowOf(taskRows(), deadTask);
        assertThat(deadRow.path("status").asText()).isEqualTo("PENDING");
        assertThat(deadRow.path("attempts").asInt()).isZero();
        assertThat(deadRow.path("lease_id").isNull()).isTrue();

        // 已认领的也能取消
        assertThat(ok(newer("task.cancel", obj("task_id", extra))).isObject()).isTrue();
        assertThat(rowOf(taskRows(), extra).path("status").asText()).isEqualTo("CANCELLED");
    }

    // ================================================================== 计划

    @Test
    @Order(4)
    void scheduleTypes() {
        JsonNode schedule = ok(newer("schedule.get", obj("task_schedule_id", scheduleId)));
        assertThat(schedule.path("id").asText()).isEqualTo(String.valueOf(scheduleId));
        assertThat(schedule.path("account").asText()).isEqualTo(acc);
        assertThat(schedule.path("task_type").asText()).isEqualTo("PROBE");
        assertThat(schedule.path("target").asText()).isEqualTo(scheduleTarget);
        assertThat(schedule.path("interval_seconds").asInt()).isEqualTo(3600);
        assertThat(schedule.path("priority").asInt()).isEqualTo(3);
        assertThat(schedule.path("activity_window_days").asInt()).isEqualTo(7);
        assertThat(schedule.path("enabled").asInt()).as("建的时候是停用").isZero();
        // 路径参数既可以是字符串也可以是数字
        assertThat(ok(newer("schedule.get", obj("task_schedule_id", String.valueOf(scheduleId))))
                .path("id").asText()).isEqualTo(String.valueOf(scheduleId));
        JsonNode schedules = ok(newer("schedule.list", null));
        assertThat(schedules.isArray()).isTrue();
        assertThat(rowOf(schedules, "account", acc)).as("全量列表里有这个计划").isNotNull();

        // 更新：优先级 / 活动窗口 / 载荷（payload 是对象）
        assertThat(ok(newer("schedule.update", obj("task_schedule_id", scheduleId, "priority", 9,
                "activity_window_days", 14, "payload", raw("{\"k\":2}")))).isObject()).isTrue();
        schedule = ok(newer("schedule.get", obj("task_schedule_id", scheduleId)));
        assertThat(schedule.path("priority").asInt()).isEqualTo(9);
        assertThat(schedule.path("activity_window_days").asInt()).isEqualTo(14);
        assertThat(schedule.path("payload").path("k").asInt()).as("payload 在回执里是对象").isEqualTo(2);
        assertThat(schedule.path("interval_seconds").asInt()).as("没改的字段原样").isEqualTo(3600);
        // 只改周期 / 启停
        assertThat(ok(newer("schedule.update", obj("task_schedule_id", scheduleId, "interval_seconds", 7200)))
                .isObject()).isTrue();
        assertThat(ok(newer("schedule.get", obj("task_schedule_id", scheduleId)))
                .path("interval_seconds").asInt()).isEqualTo(7200);
        assertThat(ok(newer("schedule.update", obj("task_schedule_id", scheduleId, "enabled", true))).isObject()).isTrue();
        assertThat(ok(newer("schedule.get", obj("task_schedule_id", scheduleId)))
                .path("enabled").asInt()).isEqualTo(1);
        assertThat(ok(newer("schedule.update", obj("task_schedule_id", scheduleId, "enabled", false))).isObject()).isTrue();
        assertThat(ok(newer("schedule.get", obj("task_schedule_id", scheduleId)))
                .path("enabled").asInt()).isEqualTo(0);
    }

    // ================================================================== 消费者 / 订阅 / 投递

    @Test
    @Order(5)
    void subscriptionDomainTypes() throws Exception {
        JsonNode consumers = ok(newer("consumer.list", obj("page", 1, "page_size", 100)));
        JsonNode consumerRow = rowOf(consumers.path("list"), "id", String.valueOf(consumerId));
        assertThat(consumerRow).as("刚建的消费者在列表里").isNotNull();
        assertThat(consumerRow.path("name").asText()).isEqualTo(consumerName);
        assertThat(consumerRow.path("poll_enabled").asBoolean()).isTrue();
        assertThat(consumerRow.path("webhook_enabled").asBoolean()).isFalse();
        assertThat(consumerRow.has("poll_token")).as("列表不回任何凭据").isFalse();

        JsonNode subscription = ok(newer("subscription.get", obj("subscription_id", subId)));
        assertThat(subscription.path("id").asText()).isEqualTo(subId);
        assertThat(subscription.path("consumer_id").asText()).isEqualTo(String.valueOf(consumerId));
        assertThat(subscription.path("name").asText()).isEqualTo(subName);
        assertThat(subscription.path("delivery_mode").asText()).isEqualTo("POLL");
        assertThat(subscription.path("order_mode").asText()).isEqualTo("PARALLEL");
        assertThat(subscription.path("visible_seconds").asInt()).isEqualTo(90);
        assertThat(subscription.path("max_attempts").asInt()).isEqualTo(4);
        assertThat(subscription.path("backoff_base_seconds").asInt()).isEqualTo(2);
        assertThat(subscription.path("enabled").asInt()).isEqualTo(1);

        JsonNode byConsumer = ok(newer("subscription.list", obj("consumer_id", consumerId, "page", 1, "page_size", 20)));
        assertThat(byConsumer.path("total").asInt()).as("这个消费者名下只有这一条订阅").isEqualTo(1);
        assertThat(byConsumer.path("list").get(0).path("id").asText()).isEqualTo(subId);
        JsonNode enabled = ok(newer("subscription.list", obj("enabled", 1, "page_size", 100)));
        assertThat(rowOf(enabled.path("list"), "id", subId)).as("enabled=1 的全量列表里有它").isNotNull();
        assertThat(rowOf(ok(newer("subscription.list", obj("page", 1, "page_size", 200))).path("list"), "id", subId))
                .as("不带过滤的全量列表里有它").isNotNull();

        // 投递视图：上报的那条消息进了投递队列（PENDING，等消费者拉取）
        JsonNode deliveries = ok(newer("delivery.list", obj("subscription_id", subId, "page", 1, "page_size", 50)));
        assertThat(deliveries.path("total").asInt()).as("一条消息一条投递").isEqualTo(1);
        JsonNode deliveryRow = deliveries.path("list").get(0);
        assertThat(deliveryRow.path("subscription_id").asText()).isEqualTo(subId);
        assertThat(deliveryRow.path("consumer_id").asText()).isEqualTo(String.valueOf(consumerId));
        assertThat(deliveryRow.path("status").asText()).isEqualTo("PENDING");
        assertThat(deliveryRow.path("attempts").asInt()).isZero();
        assertThat(ok(newer("delivery.list", obj("subscription_id", subId, "status", "dead", "page", 1, "page_size", 50)))
                .path("total").asInt()).as("按状态过滤（不分大小写）：没有死信").isZero();
        assertThat(ok(newer("delivery.requeue_dead", obj("subscription_id", subId))).path("requeued").asInt())
                .as("没有死信可重排").isZero();

        // 消费者认领并确认之后，管理端可以误投重投：DELIVERED → 重投回 PENDING
        JsonNode dispatch = pullMessages(bearer(pollToken), "{\"stream\":\"delivery\",\"wait_ms\":0}");
        assertThat(dispatch).as("消费者拉到这一条投递").hasSize(1);
        String deliveryId = dispatch.get(0).path("data").path("delivery_id").asText();
        String lease = dispatch.get(0).path("data").path("lease_id").asText();
        assertThat(dispatch.get(0).path("data").path("message").path("id").asText()).isEqualTo(idTokenOf("message"));
        JsonNode acked = pushOne(bearer(pollToken), "delivery.report",
                obj("delivery_id", deliveryId, "lease_id", lease, "outcome", "ack"));
        assertThat(acked.path("code").asInt()).as("delivery.report: %s", acked).isZero();
        assertThat(rowOf(deliveryRows(), "id", deliveryId).path("status").asText()).isEqualTo("DELIVERED");
        JsonNode redelivered = ok(newer("delivery.redeliver", obj("delivery_id", deliveryId)));
        assertThat(fieldNames(redelivered)).containsExactly("delivery_id");
        assertThat(redelivered.path("delivery_id").asText()).isEqualTo(deliveryId);
        assertThat(rowOf(deliveryRows(), "id", deliveryId).path("status").asText()).as("重投后回到 PENDING").isEqualTo("PENDING");
        assertThat(ok(newer("delivery.list", obj("subscription_id", subId, "status", "DELIVERED", "page", 1, "page_size", 50)))
                .path("total").asInt()).as("重投后不再是 DELIVERED").isZero();

        // v1.2.1 订阅记录（类 MQ 的队列管理）：统计 / 跳过 / 重订阅（SKIPPED → PENDING）/ 清队。
        // 展示字段就地回填：同一行的 subscription_name / consumer_name / message 摘要与原消息对得上
        JsonNode enriched = ok(newer("delivery.list", obj("subscription_id", subId, "page", 1, "page_size", 50)));
        JsonNode enrichedRow = enriched.path("list").get(0);
        assertThat(enrichedRow.path("subscription_name").asText()).as("订阅名就地回填").isEqualTo(subName);
        assertThat(enrichedRow.path("message").path("id").asText()).isEqualTo(idTokenOf("message"));
        assertThat(enrichedRow.path("message").path("body").asText()).isEqualTo("contract message");
        JsonNode stats = ok(newer("delivery.stats", obj()));
        assertThat(stats.path("totals").path("pending").asInt()).as("统计里有待投递").isGreaterThanOrEqualTo(1);
        assertThat(stats.path("subscriptions")).as("按订阅分组非空").isNotEmpty();
        assertThat(ok(newer("delivery.skip", obj("delivery_id", deliveryId))).path("delivery_id").asText())
                .isEqualTo(deliveryId);
        assertThat(rowOf(deliveryRows(), "id", deliveryId).path("status").asText()).isEqualTo("SKIPPED");
        assertThat(ok(newer("delivery.redeliver", obj("delivery_id", deliveryId))).path("delivery_id").asText())
                .as("重订阅：SKIPPED → PENDING").isEqualTo(deliveryId);
        assertThat(rowOf(deliveryRows(), "id", deliveryId).path("status").asText()).isEqualTo("PENDING");
        assertThat(ok(newer("delivery.skip_pending", obj("subscription_id", subId))).path("skipped").asInt())
                .as("清队：整队跳过").isEqualTo(1);
        assertThat(rowOf(deliveryRows(), "id", deliveryId).path("status").asText()).isEqualTo("SKIPPED");
        assertThat(ok(newer("delivery.redeliver", obj("delivery_id", deliveryId))).path("delivery_id").asText())
                .as("恢复原状（后面的用例还用这行 PENDING）").isEqualTo(deliveryId);
        assertThat(rowOf(deliveryRows(), "id", deliveryId).path("status").asText()).isEqualTo("PENDING");

        // 更新：可见性 / 重试额度 / 退避基数
        JsonNode updated = ok(newer("subscription.update", obj("subscription_id", subId, "visible_seconds", 120,
                "max_attempts", 6, "backoff_base_seconds", 3)));
        assertThat(updated.path("id").asText()).isEqualTo(subId);
        subscription = ok(newer("subscription.get", obj("subscription_id", subId)));
        assertThat(subscription.path("visible_seconds").asInt()).isEqualTo(120);
        assertThat(subscription.path("max_attempts").asInt()).isEqualTo(6);
        assertThat(subscription.path("backoff_base_seconds").asInt()).isEqualTo(3);
        assertThat(subscription.path("name").asText()).as("没改的字段原样").isEqualTo(subName);
        // 启停
        assertThat(ok(newer("subscription.update", obj("subscription_id", subId, "enabled", 0)))
                .path("enabled").asInt()).isZero();
        assertThat(ok(newer("subscription.get", obj("subscription_id", subId))).path("enabled").asInt()).isZero();
        assertThat(ok(newer("subscription.list", obj("consumer_id", consumerId, "enabled", 0)))
                .path("total").asInt()).isEqualTo(1);
        // 反过来：enabled=1 的列表里不能有它。上面那两条阳性断言在过滤失效时照样成立（这个消费者此刻只有一棵订阅），
        // 拆旧接口时 enabled 正是这么被丢掉的——带了等于没带
        assertThat(ok(newer("subscription.list", obj("consumer_id", consumerId, "enabled", 1)))
                .path("total").asInt()).as("enabled=1：已停用的那一棵不在里面").isZero();
        assertThat(rowOf(ok(newer("subscription.list", obj("enabled", 1, "page_size", 200))).path("list"), "id", subId))
                .as("全量 enabled=1 列表里也没有它").isNull();
        assertThat(rowOf(ok(newer("subscription.list", obj("enabled", 0, "page_size", 200))).path("list"), "id", subId))
                .as("全量 enabled=0 列表里有它").isNotNull();

        // 删除：一次性订阅
        JsonNode throwSub = ok(newer("subscription.create", obj("consumer_id", consumerId, "name", subName + "_x",
                "filter", raw("{}"), "delivery_mode", "POLL")));
        String throwSubId = throwSub.path("subscription").path("id").asText();
        idToken("sub_throw", throwSubId);
        assertThat(throwSub.path("already_exists").asBoolean()).isFalse();
        assertThat(ok(newer("subscription.delete", obj("subscription_id", throwSubId))).isObject()).isTrue();
        JsonNode goneSub = newer("subscription.get", obj("subscription_id", throwSubId));
        assertThat(goneSub.path("code").asInt()).as("已删除的订阅再查：%s", goneSub).isEqualTo(10605);
        // 重复订阅幂等：already_exists=true，回的是既有那一行
        JsonNode dup = ok(newer("subscription.create", subscriptionBody(consumerId)));
        assertThat(dup.path("already_exists").asBoolean()).isTrue();
        assertThat(dup.path("subscription").path("id").asText()).isEqualTo(subId);
        assertThat(dup.path("subscription").path("visible_seconds").asInt())
                .as("既有行带着更新后的值").isEqualTo(120);

        // 编辑订阅（v1.2.0）：改名称 / 改条件，订阅 id 不变；保存即生效——接下来入库的消息按新条件入队
        JsonNode editable = ok(newer("subscription.create", obj("consumer_id", consumerId, "name", subName + "_edit",
                "filter", raw("{\"keyword\":\"zzz-no-such-keyword\"}"), "delivery_mode", "POLL")));
        String editId = editable.path("subscription").path("id").asText();
        idToken("sub_edit", editId);
        String newFilter = "{\"contacts\":[{\"name\":\"联系人*\"}],\"groups\":[{\"name\":\"群 co*tract\"}]}";
        JsonNode edited = ok(newer("subscription.update", obj("subscription_id", editId, "name", subName + "_edited",
                "filter", raw(newFilter))));
        assertThat(edited.path("id").asText()).as("还是那一棵订阅").isEqualTo(editId);
        assertThat(edited.path("name").asText()).isEqualTo(subName + "_edited");
        assertThat(JSON.readTree(edited.path("filter").asText())).as("filter 是改后的条件（文本原样）")
                .isEqualTo(read(newFilter));
        // 同一组条件换个键序 / 先后再保存一次：同 hash，不报错也不算冲突
        assertThat(ok(newer("subscription.update", obj("subscription_id", editId,
                "filter", raw("{\"groups\":[{\"name\":\"群 co*tract\"}],\"contacts\":[{\"name\":\"联系人*\"}]}"))))
                .path("id").asText()).isEqualTo(editId);
        // 改成本消费者另一棵订阅已有的条件 → 10401，那一棵不动
        String clashId = ok(newer("subscription.create", obj("consumer_id", consumerId, "name", subName + "_clash",
                "filter", raw("{\"keyword\":\"clash\"}"), "delivery_mode", "POLL")))
                .path("subscription").path("id").asText();
        idToken("sub_clash", clashId);
        JsonNode conflict = newer("subscription.update", obj("subscription_id", clashId, "filter", raw(newFilter)));
        assertThat(conflict.path("code").asInt()).as("改成别人已有的条件：%s", conflict).isEqualTo(10401);
        assertThat(conflict.path("message").asText()).contains(editId);
        assertThat(ok(newer("subscription.get", obj("subscription_id", clashId))).path("filter").asText())
                .as("被拒的那次不改条件").isEqualTo("{\"keyword\": \"clash\"}");
        // 不手动刷快照：改完之后的下一条消息就按新条件入队。夹具里的「群」用户名不带 @chatroom（按单聊算），
        // 所以这里验的是联系人条件：消息进 contact 这个单聊，昵称「联系人 contract」对上「联系人*」；
        // 用另一个账号上报，夹具账号名下不多出会话
        editorAccount = ACC_PREFIX + "editor_" + run;
        ok(newer("account.create", obj("account", editorAccount, "wxid", wxid)));
        editor = client(editorAccount);
        JsonNode afterEdit = pushOne(editor.bearer(), "message.report",
                report(editorAccount, contact, localId(), "after edit", System.currentTimeMillis() / 1000));
        assertThat(afterEdit.path("code").asInt()).as("message.report: %s", afterEdit).isZero();
        JsonNode editedRows = ok(newer("delivery.list", obj("subscription_id", editId, "page", 1, "page_size", 50)));
        assertThat(editedRows.path("total").asInt()).as("改条件之后入库的消息进了投递队列").isEqualTo(1);
        assertThat(editedRows.path("list").get(0).path("status").asText()).isEqualTo("PENDING");
        // 删除：编辑用的两棵一次性订阅
        assertThat(ok(newer("subscription.delete", obj("subscription_id", editId))).isObject()).isTrue();
        assertThat(ok(newer("subscription.delete", obj("subscription_id", clashId))).isObject()).isTrue();

        // 删除：一次性消费者
        String throwConsumerId = ok(newer("consumer.create",
                obj("name", NAME_PREFIX + "tc_" + run, "enable_poll", true))).path("id").asText();
        idToken("consumer_throw", throwConsumerId);
        assertThat(ok(newer("consumer.delete", obj("consumer_id", throwConsumerId))).isObject()).isTrue();
        JsonNode goneConsumer = newer("consumer.delete", obj("consumer_id", throwConsumerId));
        assertThat(goneConsumer.path("code").asInt()).as("已软删的消费者再删：%s", goneConsumer).isEqualTo(10400);
    }

    // ================================================================== 查询

    @Test
    @Order(6)
    void queryTypesReadBackWhatWasReported() throws SQLException {
        // 会话
        JsonNode chats = ok(newer("chat.list", obj("account", acc, "page", 1, "page_size", 20)));
        assertThat(chats.path("total").asInt()).as("这个账号只有上报过的那一个会话").isEqualTo(1);
        JsonNode chatRow = chats.path("list").get(0);
        assertThat(chatRow.path("username").asText()).isEqualTo(chat);
        assertThat(chatRow.path("account").asText()).isEqualTo(acc);
        assertThat(chatRow.path("is_group").asBoolean()).isFalse();
        assertThat(chatRow.path("display_name").asText()).isEqualTo("会话 contract");
        assertThat(chatRow.path("message_count").asInt()).as("在册会话行的消息数取客户端上报的值").isEqualTo(1);
        assertThat(chatRow.path("last_body").asText()).isEqualTo("contract message");
        assertThat(ok(newer("chat.list", obj("account", acc, "is_group", false))).path("total").asInt()).isEqualTo(1);
        assertThat(ok(newer("chat.list", obj("account", acc, "is_group", true))).path("total").asInt()).isZero();
        assertThat(ok(newer("chat.list", obj("account", acc, "is_group", "on"))).path("total").asInt())
                .as("布尔字段接受 Spring 那几个取值词（on = true，只看群）").isZero();
        // 按名字找会话（v1.2.0）：关键字匹配会话显示名 / 昵称 / 备注 / 群名，不只是用户名；通配符不当模式解释
        assertThat(ok(newer("chat.list", obj("account", acc, "keyword", "contract"))).path("total").asInt())
                .as("用户名里没有 contract，会话显示名里有").isEqualTo(1);
        assertThat(ok(newer("chat.list", obj("keyword", "联系人 cont_act", "page", 1, "page_size", 20))).path("total").asInt())
                .as("_ 转义：按字面找，找不到").isZero();
        assertThat(ok(newer("chat.list", obj("keyword", "nobody-" + run))).path("total").asInt()).isZero();

        // 订阅条件命中预览（v1.2.0）：与投递同一份口径（同一份条件解析、同一份会话名称目录）
        String room = NAME_PREFIX + "room_" + run + "@chatroom";      // 一个真正的群（用户名带 @chatroom）
        JsonNode roomRelation = pushOne(editor.bearer(), "relation.report", obj("account", editorAccount,
                "contacts", raw("[{\"username\":\"" + room + "\",\"nick_name\":\"群 room\"}]")).toString());
        assertThat(roomRelation.path("code").asInt()).as("relation.report: %s", roomRelation).isZero();
        matcher.refresh();     // 夹具里建完订阅那次刷新在关系上报之前：目录里要有名字，得再刷一次
        String previewFilter = "{\"groups\":[{\"name\":\"群 ro*\"}],"
                + "\"contacts\":[{\"name\":\"联系人 contract\"},{\"name\":\"群 co*tract\"}]}";
        JsonNode preview = ok(newer("subscription.preview", obj("filter", raw(previewFilter))));
        assertThat(fieldNames(preview)).containsExactly("list", "scoped", "total", "truncated");
        assertThat(preview.path("scoped").asBoolean()).as("设了会话范围").isTrue();
        assertThat(preview.path("truncated").asBoolean()).isFalse();
        assertThat(preview.path("total").asInt()).isEqualTo(3);
        List<String> previewed = new ArrayList<>();
        preview.path("list").forEach(row -> previewed.add(row.path("username").asText()));
        assertThat(previewed).as("群聊条件命中的排在前，其后是联系人条件命中的")
                .startsWith(room).containsExactlyInAnyOrder(room, contact, group);
        JsonNode roomRow = preview.path("list").get(0);
        assertThat(fieldNames(roomRow)).containsExactly("is_group", "matched_by", "name", "remark", "username");
        assertThat(roomRow.path("is_group").asBoolean()).isTrue();
        assertThat(roomRow.path("name").asText()).isEqualTo("群 room");
        assertThat(roomRow.path("remark").isNull()).isTrue();
        assertThat(roomRow.path("matched_by").asText()).isEqualTo("groups");
        for (JsonNode row : preview.path("list")) {
            if (!row.path("username").asText().equals(room)) {
                assertThat(row.path("matched_by").asText()).as("%s 被联系人条件命中", row.path("username").asText())
                        .isEqualTo("contacts");
                assertThat(row.path("is_group").asBoolean()).isFalse();
            }
        }
        JsonNode unscoped = ok(newer("subscription.preview", obj()));
        assertThat(unscoped.path("scoped").asBoolean()).as("没带条件 = 全部会话：只给总数").isFalse();
        assertThat(unscoped.path("list").size()).isZero();
        assertThat(unscoped.path("total").asInt()).isGreaterThanOrEqualTo(3);
        assertThat(ok(newer("subscription.preview", null)).path("scoped").asBoolean()).isFalse();

        // 消息流（Cursor 分页）
        JsonNode messages = ok(newer("message.list", obj("chat_username", chat, "limit", 20)));
        assertThat(fieldNames(messages)).containsExactly("has_more", "list", "next_cursor");
        assertThat(messages.path("list")).hasSize(1);
        JsonNode message = messages.path("list").get(0);
        assertThat(message.path("id").asText()).isEqualTo(idTokenOf("message"));
        assertThat(message.path("chat_username").asText()).isEqualTo(chat);
        assertThat(message.path("body").asText()).isEqualTo("contract message");
        assertThat(message.path("sender_username").asText()).isEqualTo(acc);
        assertThat(message.path("type_name").asText()).isEqualTo("文本");
        assertThat(message.path("sources")).hasSize(1);
        assertThat(message.path("sources").get(0).path("account").asText()).isEqualTo(acc);
        assertThat(messages.path("has_more").asBoolean()).isFalse();
        assertThat(ok(newer("message.list", obj("chat_username", chat, "sender_username", acc, "limit", 20)))
                .path("list")).hasSize(1);
        assertThat(ok(newer("message.list", obj("chat_username", chat, "sender_username", "nobody_" + run, "limit", 20)))
                .path("list")).isEmpty();
        assertThat(ok(newer("message.list", obj("chat_username", chat, "type_name", "文本", "limit", 20)))
                .path("list")).hasSize(1);
        // 详情
        JsonNode detail = ok(newer("message.get", obj("message_id", idTokenOf("message"))));
        assertThat(detail.path("id").asText()).isEqualTo(idTokenOf("message"));
        assertThat(detail.path("chat_username").asText()).isEqualTo(chat);
        assertThat(detail.path("dedup_key").asText()).matches("^(srv|fb):.*");
        assertThat(detail.path("sources")).hasSize(1);
        assertThat(detail.path("attachments").isArray()).isTrue();
        // 检索
        assertThat(ok(newer("message.search", obj("q", "contract", "account", acc, "chat_username", chat, "limit", 20)))
                .path("list")).hasSize(1);
        JsonNode searchAll = ok(newer("message.search", obj()));
        assertThat(searchAll.path("list").isArray()).as("无任何条件也是成功回执").isTrue();

        // 联系人
        JsonNode contacts = ok(newer("contact.list", obj("account", acc, "page", 1, "page_size", 20)));
        assertThat(contacts.path("total").asInt()).isEqualTo(1);
        JsonNode contactRow = contacts.path("list").get(0);
        assertThat(contactRow.path("username").asText()).isEqualTo(contact);
        assertThat(contactRow.path("nick_name").asText()).isEqualTo("联系人 contract");
        assertThat(ok(newer("contact.list", obj("account", acc, "username", contact))).path("total").asInt()).isEqualTo(1);
        // 通讯录搜索：keyword 按 用户名 / 别名 / 昵称 / 备注 模糊匹配
        assertThat(ok(newer("contact.list", obj("account", acc, "keyword", "联系人"))).path("total").asInt())
                .as("昵称里带关键字的只有这一位").isEqualTo(1);
        assertThat(ok(newer("contact.list", obj("account", acc, "keyword", "查不到的关键字"))).path("total").asInt())
                .as("查不到就是空页").isZero();
        assertThat(ok(newer("contact.list", obj("account", acc, "keyword", "CONTRACT"))).path("total").asInt())
                .as("搜索不分大小写").isEqualTo(1);
        assertThat(ok(newer("contact.list", obj("account", acc, "keyword", "%"))).path("total").asInt())
                .as("用户输入的 % 是字面量，不当通配符").isZero();
        // 批量精确匹配：每个用户名至多回一行
        JsonNode batch = ok(newer("contact.list",
                obj("account", acc, "usernames", raw("[\"" + contact + "\",\"not-there\"]"))));
        assertThat(batch.path("list")).hasSize(1);
        assertThat(batch.path("total").asInt()).isEqualTo(1);
        assertThat(ok(newer("contact.list", obj("account", acc,
                "usernames", raw("[\"" + contact + "\",\"" + contact + "\",\" \",\"not-there\"]"))))
                .path("total").asInt()).as("空白与重复不多出行").isEqualTo(1);
        JsonNode acrossAccounts = ok(newer("contact.list", obj("usernames", raw("[\"" + contact + "\",\"not-there\"]"))));
        assertThat(acrossAccounts.path("list")).as("不带 account 也只回一行").hasSize(1);
        assertThat(ok(newer("contact.list", obj("usernames", raw("[]")))).path("total").asInt())
                .as("空清单 = 空页").isZero();

        // 群成员
        JsonNode members = ok(newer("group_member.list", obj("group_username", group, "account", acc)));
        assertThat(members.path("total").asInt()).isEqualTo(2);
        JsonNode owner = rowOf(members.path("list"), "member_username", acc);
        assertThat(owner.path("is_owner").asBoolean()).isTrue();
        assertThat(rowOf(members.path("list"), "member_username", contact).path("is_owner").asBoolean()).isFalse();

        // 去重统计
        JsonNode dedup = ok(newer("statistic.dedup", obj("chat_username", chat)));
        JsonNode dedupRow = rowOf(dedup.path("list"), "message_id", idTokenOf("message"));
        assertThat(dedupRow).as("去重视图里有这条消息").isNotNull();
        assertThat(dedupRow.path("source_accounts").asInt()).isEqualTo(1);
        assertThat(dedupRow.path("accounts")).hasSize(1);

        // 上报批次
        JsonNode batches = ok(newer("ingest_batch.list", obj("account", acc)));
        assertThat(batches.path("total").asInt()).isGreaterThanOrEqualTo(1);
        JsonNode batchRow = batches.path("list").get(0);
        assertThat(batchRow.path("account").asText()).isEqualTo(acc);
        assertThat(batchRow.path("status").asText()).isEqualTo("OK");
        assertThat(batchRow.path("n_messages").asInt()).isEqualTo(1);
        assertThat(batchRow.path("n_inserted").asInt()).isEqualTo(1);

        // 每日入库量：7 天、东八区切天
        JsonNode week = ok(newer("statistic.daily", obj("days", 7, "tz_offset_minutes", 480)));
        assertThat(week.path("timezone").asText()).isEqualTo("+08:00");
        assertThat(week.path("days").asInt()).isEqualTo(7);
        assertThat(week.path("list")).as("恰好 7 天").hasSize(7);
        LocalDate today = LocalDate.now(ZoneOffset.ofHours(8));
        assertThat(week.path("list").get(6).path("day").asText()).as("最后一天是东八区的今天").isEqualTo(today.toString());
        assertThat(week.path("list").get(0).path("day").asText()).as("第一天 = 今天往前 6 天")
                .isEqualTo(today.minusDays(6).toString());
        for (JsonNode day : week.path("list")) {
            assertThat(day.path("day").asText()).matches("\\d{4}-\\d{2}-\\d{2}");
            for (String field : List.of("batches", "failed", "messages", "inserted")) {
                assertThat(day.path(field).isIntegralNumber()).as("%s 的 %s 是数值", day.path("day"), field).isTrue();
                assertThat(day.path(field).asInt()).as("%s 的 %s 非负", day.path("day"), field).isGreaterThanOrEqualTo(0);
            }
        }
        // 再上报一批，要落进「今天」那一格
        JsonNode day = ok(newer("statistic.daily", obj("days", 1, "tz_offset_minutes", 480))).path("list").get(0);
        assertThat(day.path("day").asText()).isEqualTo(today.toString());
        int batchesBefore = day.path("batches").asInt();
        int messagesBefore = day.path("messages").asInt();
        JsonNode daily = pushOne(client.bearer(), "message.report",
                report(acc, chat, localId(), "daily contract", System.currentTimeMillis() / 1000));
        assertThat(daily.path("code").asInt()).as("再上报一批: %s", daily).isZero();
        JsonNode after = ok(newer("statistic.daily", obj("days", 1, "tz_offset_minutes", 480))).path("list").get(0);
        assertThat(after.path("batches").asInt()).as("新批次落进今天").isGreaterThanOrEqualTo(batchesBefore + 1);
        assertThat(after.path("messages").asInt()).as("新消息计入今天").isGreaterThanOrEqualTo(messagesBefore + 1);
        // 切天的正负号：东十二区的今天
        assertThat(ok(newer("statistic.daily", obj("days", 1, "tz_offset_minutes", 720)))
                .path("list").get(0).path("day").asText()).isEqualTo(LocalDate.now(ZoneOffset.ofHours(12)).toString());

        // 附件元数据：库里有什么就查什么（没有则错误路径由矩阵覆盖）
        Long attachmentId = firstAttachmentId();
        if (attachmentId != null) {
            assertThat(ok(newer("attachment.get", obj("attachment_id", String.valueOf(attachmentId))))
                    .path("id").asText()).isEqualTo(String.valueOf(attachmentId));
        }

        // 运行状态
        JsonNode status = ok(newer("status.get", null));
        assertThat(status.path("accounts").isArray()).isTrue();
        JsonNode statusRow = rowsWhere(status.path("accounts"), "account", acc).get(0);
        String fromStatus = statusRow.path("last_sync_at").asText();
        assertThat(fromStatus).as("运行状态里的 last_sync_at 同样取自游标镜像").isNotBlank();
        assertThat(fromStatus).as("与 account.get 同源、同值")
                .isEqualTo(ok(newer("account.get", obj("account", acc))).path("last_sync_at").asText());
        assertThat(java.time.OffsetDateTime.parse(fromStatus))
                .as("期间又有消息落库（去重统计用例再报了一批）：只增不减")
                .isAfterOrEqualTo(java.time.OffsetDateTime.parse(lastSyncAt));
        assertThat(statusRow.path("last_seen_at").asText()).as("活性字段取自 wx_account").isNotBlank();
        assertThat(rowsWhere(status.path("accounts"), "account", ACC_PREFIX + "tk_" + run).get(0)
                .path("last_sync_at").isNull())
                .as("没有游标的账号在运行状态里也是空").isTrue();
    }

    // ================================================================== 错误矩阵：40 种类型全覆盖

    @Test
    @Order(7)
    void everyAdminTypeReportsThePinnedErrors() {
        String ghost = ACC_PREFIX + "ghost_" + run;
        String longText = "x".repeat(300);
        String missingBlob = sha256Of("no-such-blob-" + run);
        idToken("missing_blob", missingBlob);
        long schedule = scheduleId;
        long taskOk = okTask;
        long consumer = consumerId;
        String sub = subId;
        List<Err> matrix = List.of(
                new Err("account.create", obj()),
                new Err("account.create", obj("account", acc, "wxid", wxid)),
                new Err("account.create", obj("account", longText)),
                new Err("account.delete", obj("account", ghost)),
                new Err("token.issue", obj("account", ghost, "ttl_seconds", 3600)),
                new Err("token.issue", obj("account", acc, "ttl_seconds", 10)),
                new Err("token.issue", obj("account", acc, "ttl_seconds", "soon")),
                new Err("account.list", obj("page", "x")),
                new Err("account.list", obj("page_size", "abc")),
                new Err("account.get", obj("account", ghost)),
                new Err("reg_code.issue", obj("expires_hours", "soon")),
                new Err("reg_code.revoke", obj("reg_code_id", 999999)),
                new Err("reg_code.list", obj("page", "x")),
                new Err("task.create", obj("task_type", "NOPE", "account", acc, "target", "x")),
                new Err("task.create", obj("task_type", "PROBE", "account", ghost, "target", "x")),
                new Err("task.create", obj("task_type", "PROBE", "account", acc, "target", "x", "payload", "not json")),
                new Err("task.create", obj("account", acc, "target", "x")),
                new Err("task.create", obj()),
                new Err("task.cancel", obj("task_id", "abc")),
                new Err("task.cancel", obj("task_id", 999999999)),
                new Err("task.reset", obj("task_id", 999999999)),
                new Err("task.reset", obj("task_id", taskOk)),
                new Err("task.list", obj("page", "abc")),
                new Err("task.list", obj("page_size", "abc")),
                new Err("task_run.list", obj("task_id", "abc")),
                new Err("task_run.list", obj("page", "abc")),
                new Err("schedule.create",
                        obj("task_type", "PROBE", "interval_seconds", 60, "daily_at", "08:00:00")),
                new Err("schedule.create", obj("task_type", "SEND_MESSAGE", "interval_seconds", 60)),
                new Err("schedule.create", obj("task_type", "PROBE", "payload", "not json")),
                new Err("schedule.create", obj("interval_seconds", 60)),
                new Err("schedule.create", obj("task_type", "PROBE", "daily_at", "25:99")),
                new Err("schedule.get", obj("task_schedule_id", "abc")),
                new Err("schedule.get", obj("task_schedule_id", 999999999)),
                new Err("schedule.update", obj("task_schedule_id", 999999999, "priority", 1)),
                new Err("schedule.update", obj("task_schedule_id", schedule)),
                new Err("consumer.create", obj()),
                new Err("consumer.list", obj("page", "abc")),
                new Err("consumer.delete", obj("consumer_id", "abc")),
                new Err("consumer.delete", obj("consumer_id", 999999)),
                new Err("subscription.create",
                        obj("consumer_id", 999, "name", "x", "filter", raw("{}"), "delivery_mode", "POLL")),
                new Err("subscription.create",
                        obj("consumer_id", consumer, "name", "x", "filter", raw("{\"nope\":1}"), "delivery_mode", "POLL")),
                new Err("subscription.create",
                        obj("consumer_id", "abc", "name", "x", "filter", raw("{}"), "delivery_mode", "POLL")),
                new Err("subscription.update", obj("subscription_id", 999999999)),
                new Err("subscription.update", obj("subscription_id", sub)),
                new Err("subscription.update", obj("subscription_id", sub, "visible_seconds", 0)),
                new Err("subscription.update", obj("subscription_id", sub, "filter", raw("{\"nope\":1}"))),
                new Err("subscription.update",
                        obj("subscription_id", sub, "filter", raw("{\"groups\":[{\"name\":[\"not\",\"a\",\"string\"]}]}"))),
                new Err("subscription.update", obj("subscription_id", sub, "delivery_mode", "SQS")),
                new Err("subscription.update", obj("subscription_id", sub, "name", "n".repeat(65))),
                new Err("subscription.preview", obj("filter", raw("{\"contacts\":\"wxid_a\"}"))),
                new Err("subscription.delete", obj("subscription_id", 999999999)),
                new Err("subscription.get", obj("subscription_id", 999999999)),
                new Err("subscription.list", obj("consumer_id", "abc")),
                new Err("subscription.list", obj("enabled", "two")),
                new Err("subscription.list", obj("enabled", 2)),
                new Err("delivery.list", obj("subscription_id", 999999999)),
                new Err("delivery.list", obj("subscription_id", sub, "status", "WEIRD")),
                new Err("delivery.requeue_dead", obj("subscription_id", 999999999)),
                new Err("delivery.redeliver", obj("delivery_id", 999999999)),
                new Err("delivery.redeliver", obj("delivery_id", "abc")),
                new Err("delivery.skip", obj("delivery_id", 999999999)),
                new Err("delivery.skip", obj("delivery_id", "abc")),
                new Err("delivery.skip", obj()),
                new Err("delivery.skip_pending", obj("subscription_id", 999999999)),
                new Err("delivery.skip_pending", obj()),
                // 必填字段缺失：统一 10101（含原路径参数落进 data 后的缺失）
                new Err("message.list", obj()),
                new Err("task.cancel", obj()),
                new Err("schedule.get", obj()),
                new Err("consumer.delete", obj()),
                new Err("delivery.redeliver", obj()),
                new Err("chat.list", obj("page", "abc")),
                new Err("chat.list", obj("is_group", "maybe", "page", 1, "page_size", 1)),
                new Err("chat.list", obj("keyword", "k".repeat(65), "page", 1, "page_size", 1)),
                new Err("message.list", obj("chat_username", chat, "limit", "abc")),
                new Err("message.search", obj("q", longText)),
                new Err("message.get", obj("message_id", "abc")),
                new Err("message.get", obj("message_id", 999999999999L)),
                new Err("contact.list", obj("page", "abc")),
                new Err("contact.list", obj("keyword", "k".repeat(65))),
                new Err("contact.list", obj("usernames", raw("[\"" + "u".repeat(65) + "\"]"))),
                new Err("contact.list", obj("usernames", raw("[" + String.join(",", Collections.nCopies(201, "\"u\"")) + "]"))),
                new Err("group_member.list", obj("group_username", group, "page", "abc")),
                new Err("attachment.get", obj("attachment_id", "abc")),
                new Err("attachment.get", obj("attachment_id", 999999999)),
                new Err("statistic.dedup", obj("page", "abc")),
                new Err("statistic.daily", obj("days", 0)),
                new Err("statistic.daily", obj("days", 91)),
                new Err("statistic.daily", obj("days", "abc")),
                new Err("statistic.daily", obj("tz_offset_minutes", 999)),
                new Err("ingest_batch.list", obj("page", "abc")),
                new Err("status.get", null),
                new Err("blob.get", obj("sha256", "abc")),
                new Err("blob.get", obj("sha256", missingBlob)));
        assertThat(matrix).as("错误矩阵的行数").hasSizeGreaterThan(70);

        if (RECORD) {
            for (Err err : matrix) {
                JsonNode reply = newer(err.type(), err.data());
                matrixGolden.add(obj("type", err.type(),
                        "code", reply.path("code").asInt(),
                        "message", canon(reply.path("message").asText()),
                        "error", canon(errorOf(reply))));
            }
            return;
        }
        assertThat(goldenMatrix.size()).as("矩阵行数与录制时一致").isEqualTo(matrix.size());
        List<String> failures = new ArrayList<>();
        for (int i = 0; i < matrix.size(); i++) {
            Err err = matrix.get(i);
            JsonNode expected = goldenMatrix.get(i);
            try {
                assertThat(expected.path("type").asText()).isEqualTo(err.type());
                JsonNode reply = newer(err.type(), err.data());
                assertThat(reply.path("code").asInt(-1)).as("code").isEqualTo(expected.path("code").asInt(-2));
                assertThat(canon(reply.path("message").asText())).as("message").isEqualTo(expected.path("message").asText());
                JsonNode actualError = canon(errorOf(reply));
                if (expected.path("error").isNull() || expected.path("error").isMissingNode()) {
                    assertThat(actualError).as("error[]（录制时没有）").isNull();
                } else {
                    assertThat(actualError).as("error[]").isEqualTo(expected.path("error"));
                }
                if (expected.path("code").asInt() != 0) {
                    assertThat(reply.path("data").isNull() || reply.path("data").isMissingNode())
                            .as("失败时 data=null").isTrue();
                }
            } catch (AssertionError | RuntimeException e) {
                failures.add(err.type() + " " + err.data() + " → " + e.getMessage().lines().limit(3)
                        .collect(java.util.stream.Collectors.joining(" | ")));
            }
        }
        assertThat(failures).as("与录制的契约不一致的行").isEmpty();
    }

    // ================================================================== 取值口径

    @Test
    @Order(8)
    void bindingRulesAreThePinnedOnes() {
        // 必填字段缺失 → 10101，error[] 指到字段
        JsonNode missing = newer("message.list", obj());
        assertThat(missing.path("code").asInt()).isEqualTo(10101);
        assertThat(missing.path("error").get(0).path("field").asText()).isEqualTo("chat_username");
        assertThat(missing.path("error").get(0).path("code").asText()).isEqualTo("PARAM_MISSING");
        for (Err err : List.of(new Err("task.cancel", obj()), new Err("schedule.get", obj()),
                new Err("consumer.delete", obj()), new Err("delivery.redeliver", obj()))) {
            assertThat(newer(err.type(), err.data()).path("code").asInt()).as("%s 缺路径参数", err.type()).isEqualTo(10101);
        }
        // 无参查询忽略多余字段
        assertThat(newer("status.get", obj("whatever", 1)).path("code").asInt()).isZero();
    }

    /** 覆盖率自检：管理类 41 种类型在本类里都经消息接口发过（成功路径或错误路径）。 */
    @Test
    @Order(9)
    void everyAdminTypeWasExercised() {
        Set<String> adminTypes = new TreeSet<>();
        for (MessageType type : MessageType.values()) {
            if (type.allowed().contains(MessagePrincipal.Kind.ADMIN)) {
                adminTypes.add(type.code());
            }
        }
        assertThat(adminTypes).as("目录里的管理类类型数").hasSize(44);
        assertThat(exercisedTypes).as("blob.get 至少走过错误路径").contains("blob.get");
        assertThat(exercisedTypes).containsExactlyElementsOf(adminTypes);
        assertThat(exercisedTypes).as("本类经消息接口发过的管理类类型").containsExactlyElementsOf(adminTypes);
        // blob.get 的成功路径（字节 → base64、内联上限）在 MessagePushIntegrationTest 里逐字段断言，本类只走它的错误路径
        adminTypes.remove("blob.get");
        assertThat(shapedTypes).as("其余每种类型都取到过成功回执的形状").containsExactlyElementsOf(adminTypes);
    }

    // ================================================================== 调用助手

    private Client client(String account) {
        var token = tokenService.issueForAccount(account, 7776000);
        return new Client(account, token.accessToken(), token.refreshToken());
    }

    /** 管理类消息：admin 推一条，返回它的回执。 */
    private JsonNode newer(String type, ObjectNode data) {
        exercisedTypes.add(type);
        JsonNode envelope = push(adminBearer, msg(type, data == null ? null : data.toString()));
        JsonNode replies = envelope.path("data").path("replies");
        assertThat(replies.isArray()).as("%s 整批未被处理: %s", type, envelope).isTrue();
        assertThat(replies).hasSize(1);
        JsonNode reply = replies.get(0);
        if (reply.path("code").asInt(-1) == 0) {
            rememberShape(type, reply.path("data"));
        }
        return reply;
    }

    /** client 类消息（上报 / 任务汇报）：带 client 令牌推一条，返回它的回执。 */
    private JsonNode asClient(String type, ObjectNode data) {
        return pushOne(client.bearer(), type, data);
    }

    /** 断言成功，返回回执 data。 */
    private JsonNode ok(JsonNode reply) {
        assertThat(reply.path("code").asInt(-1)).as("回执成功（实际 %s）", reply).isZero();
        return reply.path("data");
    }

    private void rememberShape(String type, JsonNode data) {
        shapedTypes.add(type);
        if (RECORD) {
            if (data == null || data.isNull()) {
                return;
            }
            JsonNode shape = shapes.get(type);
            if (shape == null) {
                shape = placeholderFor(data);
                shapes.put(type, shape);
            }
            mergeShape(shape, data);
        } else {
            JsonNode golden = goldenShapes.path(type);
            assertThat(!golden.isMissingNode()).as("%s 在 %s 里没有录过形状", type, SHAPES_FILE).isTrue();
            if (data == null || data.isNull()) {
                assertThat(golden.isNull()).as("%s 的回执形状（对照拆除前录制的 %s）", type, SHAPES_FILE).isTrue();
                return;
            }
            assertShape(golden, data, type);
        }
    }

    private void write(String name, Object content) {
        try {
            Files.createDirectories(GOLDEN_DIR);
            Files.writeString(GOLDEN_DIR.resolve(name), JSON.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(content) + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ================================================================== 构造

    /** 键值对 → JSON 对象：String → 文本，Integer / Long → 数值，Boolean → 布尔，null → null，Raw → 原样 JSON。 */
    private static ObjectNode obj(Object... kv) {
        ObjectNode node = JSON.createObjectNode();
        for (int i = 0; i < kv.length; i += 2) {
            String key = (String) kv[i];
            Object value = kv[i + 1];
            if (value == null) {
                node.putNull(key);
            } else if (value instanceof Raw rawValue) {
                node.set(key, read(rawValue.json));
            } else if (value instanceof Integer n) {
                node.put(key, n);
            } else if (value instanceof Long n) {
                node.put(key, n);
            } else if (value instanceof Boolean b) {
                node.put(key, b);
            } else if (value instanceof JsonNode node1) {
                node.set(key, node1);
            } else {
                node.put(key, String.valueOf(value));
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
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private long createTask(String suffix) {
        JsonNode reply = newer("task.create", obj("task_type", "PROBE", "account", acc,
                "target", NAME_PREFIX + "task_" + suffix + "_" + run, "payload", raw("{\"k\":1}")));
        assertThat(reply.path("code").asInt()).as("建任务: %s", reply).isZero();
        long id = ok(reply).path("task_id").asLong();
        idToken("task_" + suffix, String.valueOf(id));
        return id;
    }

    /** 关闭状态的间隔计划（enabled=false：不产生任何实际派发）。 */
    private ObjectNode scheduleBody() {
        return obj("account", acc, "task_type", "PROBE", "target", scheduleTarget, "interval_seconds", 3600,
                "priority", 3, "activity_window_days", 7, "enabled", false);
    }

    private ObjectNode subscriptionBody(long owner) {
        return obj("consumer_id", owner, "name", subName, "filter", raw("{\"chats\":[\"" + chat + "\"]}"),
                "delivery_mode", "POLL", "order_mode", "PARALLEL", "visible_seconds", 90, "max_attempts", 4,
                "backoff_base_seconds", 2);
    }

    private ObjectNode relations() {
        return obj("account", acc,
                "contacts", raw("[{\"username\":\"" + contact + "\",\"nick_name\":\"联系人 contract\"}]"),
                "groups", raw("[{\"username\":\"" + group + "\",\"display_name\":\"群 contract\",\"member_count\":2}]"),
                "group_members", raw("[{\"group_username\":\"" + group + "\",\"member_username\":\"" + contact
                        + "\",\"nick_name\":\"成员\"},{\"group_username\":\"" + group + "\",\"member_username\":\"" + acc
                        + "\",\"is_owner\":true}]"),
                "labels", raw("[]"), "label_members", raw("[]"),
                "conversations", raw("[{\"username\":\"" + chat + "\",\"is_group\":false,\"display_name\":\"会话 contract\","
                        + "\"message_count\":1}]"));
    }

    /** 测试消息的 local_id：毫秒时间戳的尾数，同一个 JVM 里每次调用不同。 */
    private static long localId() {
        return Math.abs(System.nanoTime() % 1_000_000_000L);
    }

    private JsonNode taskRows() {
        return ok(newer("task.list", obj("account", acc, "page_size", 50))).path("list");
    }

    private JsonNode deliveryRows() {
        return ok(newer("delivery.list", obj("subscription_id", subId, "page_size", 50))).path("list");
    }

    private JsonNode regCodeRow() {
        return rowOf(ok(newer("reg_code.list", obj("page", 1, "page_size", 100))).path("list"), "id", regCodeId);
    }

    private Long firstAttachmentId() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT id FROM wx_message_attachment ORDER BY id LIMIT 1")) {
            return rs.next() ? rs.getLong(1) : null;
        }
    }

    // ================================================================== 归一与比较

    private void idToken(String name, String id) {
        idTokens.put(id, "<ID:" + name + ">");
    }

    private String idTokenOf(String name) {
        return idTokens.entrySet().stream().filter(e -> e.getValue().equals("<ID:" + name + ">"))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
    }

    /** 夹具里的随机段与自增 id 换成占位符（录制与比对用同一套，才能逐字比较）。 */
    private String canon(String text) {
        String out = text.replace(run, "<UID>");
        // 「status 只允许 A/B/C/D」里的可取值清单随服务端 Set 的迭代序而变（同一份代码两次启动顺序不同）：排成字典序再比
        Matcher alternatives = Pattern.compile("(\\S+) 只允许 ([A-Z/]+)").matcher(out);
        StringBuilder sortedOut = new StringBuilder();
        while (alternatives.find()) {
            List<String> sorted = new ArrayList<>(List.of(alternatives.group(2).split("/")));
            Collections.sort(sorted);
            alternatives.appendReplacement(sortedOut,
                    Matcher.quoteReplacement(alternatives.group(1) + " 只允许 " + String.join("/", sorted)));
        }
        alternatives.appendTail(sortedOut);
        out = sortedOut.toString();
        for (Map.Entry<String, String> token : idTokens.entrySet()) {
            out = Pattern.compile("(?<![0-9A-Za-z])" + Pattern.quote(token.getKey()) + "(?![0-9A-Za-z])")
                    .matcher(out).replaceAll(Matcher.quoteReplacement(token.getValue()));
        }
        return out;
    }

    private JsonNode canon(JsonNode node) {
        return node == null ? null : read(canon(node.toString()));
    }

    /** error[]：按 JSON 文本排序成规范序（校验器的违例集合无序），没有则 null。 */
    private static JsonNode errorOf(JsonNode envelope) {
        JsonNode error = envelope.get("error");
        if (error == null || error.isNull() || !error.isArray() || error.isEmpty()) {
            return null;
        }
        List<String> canonical = new ArrayList<>();
        for (JsonNode item : error) {
            canonical.add(item.toString());
        }
        Collections.sort(canonical);
        ArrayNode out = JSON.createArrayNode();
        for (String item : canonical) {
            out.add(read(item));
        }
        return out;
    }

    /**
     * 形状的一叶：{@code s} 文本 / {@code b} 布尔 / {@code n} 数值；同一处先后出现过几种就记几种（{@code s|n}）。
     * 只见过空值的地方记成 {@code null}（比对时什么都认）。
     */
    private static String kindOf(JsonNode value) {
        return value.isTextual() ? "s" : value.isBoolean() ? "b" : "n";
    }

    /**
     * 把一次回执的 {@code data} 并进这种类型已录的形状里：对象取键的并集，数组把所有元素并进第一个元素，
     * 叶子取类型的并集。空值不携带类型信息，跳过。{@code payload} / {@code result} 这类任意 JSON 对象
     * 只记「是个对象」，里面的键是调用方的数据，不进契约。
     */
    private static JsonNode mergeShape(JsonNode shape, JsonNode node) {
        if (node == null || node.isNull()) {
            return shape;
        }
        if (shape.isTextual() && "null".equals(shape.asText()) && (node.isObject() || node.isArray())) {
            return mergeShape(placeholderFor(node), node);   // 先前只见过空值，这次来了对象 / 数组
        }
        if (shape.isObject() && node.isObject()) {
            ObjectNode target = (ObjectNode) shape;
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (FREE_FORM.contains(field.getKey())) {
                    if (target.get(field.getKey()) == null) {
                        target.set(field.getKey(), placeholderFor(field.getValue()));
                    }
                    continue;
                }
                JsonNode child = target.get(field.getKey());
                if (child == null) {
                    child = placeholderFor(field.getValue());
                }
                target.set(field.getKey(), mergeShape(child, field.getValue()));
            }
            return shape;
        }
        if (shape.isArray() && node.isArray()) {
            ArrayNode target = (ArrayNode) shape;
            for (JsonNode item : node) {
                JsonNode first = target.isEmpty() ? placeholderFor(item) : target.get(0);
                if (target.isEmpty()) {
                    target.add(first);
                }
                target.set(0, mergeShape(first, item));
            }
            return shape;
        }
        if (shape.isTextual()) {
            String kinds = shape.asText();
            String kind = kindOf(node);
            if (kinds.equals("null")) {
                return TextNode.valueOf(kind);            // 第一次见到非空值：类型定下来
            }
            return List.of(kinds.split("\\|")).contains(kind) ? shape : TextNode.valueOf(kinds + "|" + kind);
        }
        return shape;
    }

    /** 新叶子的占位：按值的形态建一个空壳（对象 / 数组 / 「只见过空值」的叶子）。 */
    private static JsonNode placeholderFor(JsonNode value) {
        if (value.isObject()) {
            return JSON.createObjectNode();
        }
        if (value.isArray()) {
            return JSON.createArrayNode();
        }
        return JSON.getNodeFactory().textNode(value.isNull() ? "null" : kindOf(value));
    }

    /**
     * 比对形状：键集合逐层相同；数组元素逐个对照录下来的元素形状；叶子的类型在录下来的类型之内。
     * 空值、空对象、空数组不携带信息，放行——它们随数据状态变化（还没认领的任务没有 lease_id），
     * 不是契约的一部分。
     */
    private static void assertShape(JsonNode shape, JsonNode node, String path) {
        if (node == null || node.isNull() || (node.isContainerNode() && node.isEmpty())) {
            return;
        }
        if (shape.isObject()) {
            assertThat(node.isObject()).as("%s 是对象", path).isTrue();
            assertThat(fieldNames(node)).as("%s 的键集合", path).containsExactlyElementsOf(fieldNames(shape));
            Iterator<Map.Entry<String, JsonNode>> fields = shape.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String key = field.getKey();
                if (FREE_FORM.contains(key)) {
                    assertThat(node.get(key).isNull() || node.get(key).isObject())
                            .as("%s.%s 是任意 JSON 对象", path, key).isTrue();
                    continue;
                }
                assertShape(field.getValue(), node.get(key), path + "." + key);
            }
        } else if (shape.isArray()) {
            assertThat(node.isArray()).as("%s 是数组", path).isTrue();
            if (!shape.isEmpty()) {
                for (int i = 0; i < node.size(); i++) {
                    assertShape(shape.get(0), node.get(i), path + "[]");
                }
            }
        } else {
            String recorded = shape.asText();
            List<String> kinds = List.of(recorded.split("\\|"));
            assertThat(recorded.equals("null") || kinds.contains(kindOf(node)))
                    .as("%s 的值类型（录制时见过的类型：%s）", path, recorded).isTrue();
        }
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new TreeSet<>();
        if (node != null && node.isObject()) {
            node.fieldNames().forEachRemaining(names::add);
        }
        return names;
    }

    private static JsonNode rowsWhere(JsonNode list, String field, String value) {
        ArrayNode out = JSON.createArrayNode();
        for (JsonNode row : list) {
            if (value.equals(row.path(field).asText())) {
                out.add(row);
            }
        }
        return out;
    }

    private static JsonNode rowOf(JsonNode list, String field, String value) {
        if (list == null || !list.isArray()) {
            return null;
        }
        for (JsonNode row : list) {
            if (value.equals(row.path(field).asText())) {
                return row;
            }
        }
        return null;
    }

    /** 列表里 {@code id} 等于给定值的那一行。 */
    private static JsonNode rowOf(JsonNode list, long id) {
        return rowOf(list, "id", String.valueOf(id));
    }

    /** task 流的下发数组里，{@code data.task_id} 等于给定任务的那一条的下标。 */
    private static int indexOfDispatch(JsonNode messages, long taskId) {
        for (int i = 0; i < messages.size(); i++) {
            if (String.valueOf(taskId).equals(messages.get(i).path("data").path("task_id").asText())) {
                return i;
            }
        }
        throw new AssertionError("task 流的下发里没有任务 " + taskId + ": " + messages);
    }
}
