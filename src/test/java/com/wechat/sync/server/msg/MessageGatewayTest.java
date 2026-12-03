package com.wechat.sync.server.msg;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiError;
import fun.commons.framework4j.web.ApiException;
import fun.commons.framework4j.web.ApiResponse;
import fun.commons.framework4j.ratelimit.config.RateLimitProperties;
import fun.commons.framework4j.ratelimit.service.RateLimitService;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.converter.HttpMessageNotReadableException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 推送网关（纯单元测试，不起 Spring）：批级校验、条级信封校验、两级鉴权、逐条限流、
 * 按 {@code mid} 的幂等回放、异常翻译与回执归一化。处理器、限流、Redis 全部是测试内的替身，
 * 只验证网关自己的编排。
 */
class MessageGatewayTest {

    record Sample(@NotBlank(message = "name 不能为空") String name) {
    }

    private static final String TS = "1795586400123";
    private static final Pattern ULID = Pattern.compile("^[sd]-[0-9A-HJKMNP-TV-Z]{26}$");

    private final ObjectMapper mapper = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final MessageCodec codec = new MessageCodec(mapper, Validation.buildDefaultValidatorFactory().getValidator());
    private final MessageProperties properties = new MessageProperties();

    /** 类型 → 测试处理器（未登记的类型用默认处理器，只记执行次数）。 */
    private final Map<MessageType, MessageHandler> handlers = new EnumMap<>(MessageType.class);
    /** 每个类型的执行次数。 */
    private final Map<MessageType, AtomicInteger> executions = new EnumMap<>(MessageType.class);
    /** 跨处理器可见的状态（验证批内顺序执行）。 */
    private final Map<String, String> sharedState = new HashMap<>();
    /** Redis 替身：key → value。 */
    private final Map<String, String> redisStore = new ConcurrentHashMap<>();
    /** 限流替身：key → 已用次数。 */
    private final Map<String, Integer> rateCounters = new ConcurrentHashMap<>();

    private MessageGateway gateway;

    private final MessagePrincipal admin = new MessagePrincipal(MessagePrincipal.Kind.ADMIN, "ops", "admin",
            Map.of("uid", "ops", "roles", List.of("admin")), 0);
    private final MessagePrincipal client = new MessagePrincipal(MessagePrincipal.Kind.CLIENT, "wxid_a", "client",
            Map.of("account", "wxid_a", "roles", List.of("client")), 0);

    @BeforeEach
    void setUp() {
        @SuppressWarnings("unchecked")
        ObjectProvider<RateLimitService> serviceProvider = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<RateLimitProperties> propertiesProvider = mock(ObjectProvider.class);
        RateLimitService rateLimitService = mock(RateLimitService.class);
        RateLimitProperties rateLimitProperties = mock(RateLimitProperties.class);
        when(rateLimitProperties.getKeyPrefix()).thenReturn("rl");
        when(rateLimitProperties.getWhitelistIps()).thenReturn(List.of());
        when(rateLimitService.tryAcquire(anyString(), anyInt(), anyLong())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            int limit = inv.getArgument(1);
            int used = rateCounters.merge(key, 1, Integer::sum);
            return new RateLimitService.AcquireResult(used <= limit, Math.min(used, limit), limit,
                    System.currentTimeMillis() + 60_000L);
        });
        when(serviceProvider.getIfAvailable()).thenReturn(rateLimitService);
        when(propertiesProvider.getIfAvailable()).thenReturn(rateLimitProperties);

        @SuppressWarnings("unchecked")
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(inv -> redisStore.putIfAbsent(inv.getArgument(0), inv.getArgument(1)) == null);
        when(ops.get(anyString())).thenAnswer(inv -> redisStore.get((String) inv.getArgument(0)));
        doAnswer(inv -> {
            redisStore.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(ops).set(anyString(), anyString(), any(Duration.class));
        when(redis.delete(anyString())).thenAnswer(inv -> redisStore.remove((String) inv.getArgument(0)) != null);

        MessageHandlerRegistry registry = new MessageHandlerRegistry(List.of(binding -> {
            for (MessageType type : MessageType.values()) {
                // 测试体在上下文建好之后才登记处理器，所以每次调用时才查表
                binding.on(type, (principal, data) -> {
                    count(type);
                    MessageHandler custom = handlers.get(type);
                    return custom != null ? custom.handle(principal, data) : Map.of("ok", true);
                });
            }
        }));
        gateway = new MessageGateway(registry, codec, new MessageIdempotencyStore(redis, codec, properties),
                new MessageRateLimiter(serviceProvider, propertiesProvider), new MessageErrors(), properties);
    }

    private void count(MessageType type) {
        executions.computeIfAbsent(type, k -> new AtomicInteger()).incrementAndGet();
    }

    private int executionsOf(MessageType type) {
        AtomicInteger n = executions.get(type);
        return n == null ? 0 : n.get();
    }

    private JsonNode msg(String mid, String type, String data) {
        return msgWithVersion(mid, type, data, 1);
    }

    private JsonNode msgWithVersion(String mid, String type, String data, int version) {
        Map<String, Object> envelope = new HashMap<>();
        envelope.put("v", version);
        envelope.put("mid", mid);
        envelope.put("type", type);
        envelope.put("ts", TS);
        if (data != null) {
            try {
                envelope.put("data", mapper.readTree(data));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        return mapper.valueToTree(envelope);
    }

    private MessageGateway.Context ctx() {
        return new MessageGateway.Context(MessageGateway.Transport.WEBSOCKET, "trace-0001", admin.scope(), null);
    }

    private MessageEnvelope pushOne(JsonNode message) {
        return gateway.pushOne(admin, ctx(), message).replies().get(0);
    }

    /** 回执 data（网关产出的一定是 JSON 树）。 */
    private static JsonNode data(MessageEnvelope reply) {
        assertThat(reply.data() == null || reply.data() instanceof JsonNode)
                .as("回执 data 是 JSON 树（失败时为 null）").isTrue();
        return (JsonNode) reply.data();
    }

    // ================================================================== 批级

    @Test
    void batchLevelRejectionsProcessNothing() {
        assertThatThrownBy(() -> gateway.push(admin, ctx(), List.of()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
        assertThatThrownBy(() -> gateway.push(admin, ctx(), null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));

        List<JsonNode> tooMany = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            tooMany.add(msg("mid-" + String.format("%04d", i), "status.get", null));
        }
        assertThatThrownBy(() -> gateway.push(admin, ctx(), tooMany))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));

        assertThatThrownBy(() -> gateway.push(admin, ctx(), List.of(
                msg("m-00000001", "status.get", null), msgWithVersion("m-00000002", "status.get", null, 2))))
                .isInstanceOfSatisfying(ApiException.class, e ->
                        assertThat(e.getMessage()).as("不支持的信封版本整批拒绝").contains("v=1"));

        assertThatThrownBy(() -> gateway.push(MessagePrincipal.ANONYMOUS, new MessageGateway.Context(
                MessageGateway.Transport.HTTP, "t", "ip:1.2.3.4", "anonymous:1.2.3.4"),
                List.of(msg("m-00000003", "status.get", null))))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(10200);
                    assertThat(e.getMessage()).as("匿名批次不泄露类型目录").doesNotContain("status.get");
                });

        assertThat(executionsOf(MessageType.STATUS_GET)).as("批级拒绝时一条都不执行").isZero();
    }

    @Test
    void anonymousBatchOfOnlyAuthRegisterIsProcessed() {
        MessageGateway.Context anonymous = new MessageGateway.Context(
                MessageGateway.Transport.HTTP, "t", "ip:1.2.3.4", "anonymous:1.2.3.4");
        List<MessageEnvelope> replies = gateway.push(MessagePrincipal.ANONYMOUS, anonymous, List.of(
                msg("anon-0000001", "auth.register", "{\"reg_code\":\"wxreg_x\",\"account\":\"wxid_new\","
                        + "\"wxid\":\"wxid_new\",\"hostname\":\"h\"}"))).replies();

        assertThat(replies).hasSize(1);
        assertThat(replies.get(0).isOk()).isTrue();
        assertThat(executionsOf(MessageType.AUTH_REGISTER)).isEqualTo(1);
    }

    // ================================================================== 条级：信封与类型

    @Test
    void envelopeViolationsFailOnlyTheirOwnMessage() {
        List<MessageEnvelope> replies = gateway.push(admin, ctx(), List.of(
                msg("m-00000011", "status.get", null),                                  // 合法
                mapper.createObjectNode().put("type", "status.get").put("ts", TS),     // 缺 mid
                msg("short", "status.get", null),                                       // mid 过短
                mapper.createObjectNode().put("mid", "m-00000013").put("ts", TS),       // 缺 type
                mapper.createObjectNode().put("mid", "m-00000014").put("type", "status.get").put("ts", "12"),
                msg("m-00000015", "status.get", "[1,2]"),                              // data 非对象
                msg("m-00000016", "no_such.type", null),                                // 未知类型
                msg("m-00000017", "status.get", null)                                   // 合法
        )).replies();

        assertThat(replies).hasSize(8).as("每条请求恰好一条回执");
        assertThat(replies).extracting(MessageEnvelope::replyTo)
                .containsExactly("m-00000011", null, "short", "m-00000013", "m-00000014", "m-00000015",
                        "m-00000016", "m-00000017");
        int[] expectedCodes = {0, 10101, 10102, 10101, 10102, 10102, 10102, 0};
        String[] expectedFields = {null, "mid", "mid", "type", "ts", "data", "type", null};
        for (int i = 0; i < replies.size(); i++) {
            assertThat(replies.get(i).code()).as("replies[%d].code", i).isEqualTo(expectedCodes[i]);
            if (expectedFields[i] != null) {
                assertThat(replies.get(i).error()).hasSize(1);
                assertThat(replies.get(i).error().get(0).field()).isEqualTo(expectedFields[i]);
                assertThat(data(replies.get(i))).as("失败回执 data 为 null").isNull();
            } else {
                assertThat(replies.get(i).error()).as("成功回执省略 error").isNull();
                assertThat(data(replies.get(i)).isObject()).isTrue();
            }
        }
        assertThat(replies.get(2).error().get(0).rejectedValue()).isEqualTo("short");
        assertThat(replies.get(4).error().get(0).rejectedValue()).isEqualTo("12");
        assertThat(replies.get(6).error().get(0).code()).as("未知类型的子码").isEqualTo("UNKNOWN_TYPE");
        assertThat(replies.get(6).message()).contains("no_such.type");
        assertThat(executionsOf(MessageType.STATUS_GET)).isEqualTo(2);
    }

    @Test
    void subjectWithoutRightGetsForbiddenPerMessageWhileOthersProceed() {
        List<MessageEnvelope> replies = gateway.push(client, new MessageGateway.Context(
                MessageGateway.Transport.WEBSOCKET, "t", client.scope(), null), List.of(
                msg("m-00000021", "heartbeat.report", "{\"account\":\"wxid_a\"}"),
                msg("m-00000022", "status.get", null),
                msg("m-00000023", "heartbeat.report", "{\"account\":\"wxid_a\"}"))).replies();

        assertThat(replies).extracting(MessageEnvelope::code).containsExactly(0, 10300, 0);
        assertThat(replies.get(1).error().get(0).code()).isEqualTo("FORBIDDEN");
        assertThat(replies.get(1).error().get(0).rejectedValue()).isEqualTo("status.get");
        assertThat(executionsOf(MessageType.HEARTBEAT_REPORT)).isEqualTo(2);
        assertThat(executionsOf(MessageType.STATUS_GET)).isZero();
    }

    // ================================================================== 条级：限流

    @Test
    void rateLimitIsPerMessageWithRetryAfterOnTheThrottledOne() {
        List<JsonNode> batch = new ArrayList<>();
        for (int i = 0; i < 31; i++) {
            batch.add(msg(String.format("m-%08d", 100 + i), "message.report", "{\"account\":\"wxid_a\"}"));
        }
        MessageGateway.PushResult result = gateway.push(client, new MessageGateway.Context(
                MessageGateway.Transport.WEBSOCKET, "t", client.scope(), null), batch);

        assertThat(result.replies()).hasSize(31);
        assertThat(result.replies()).filteredOn(MessageEnvelope::isOk).hasSize(30);
        MessageEnvelope throttled = result.replies().get(30);
        assertThat(throttled.code()).isEqualTo(10500);
        assertThat(throttled.error().get(0).code()).isEqualTo("RATE_LIMITED");
        assertThat(throttled.error().get(0).field()).isEqualTo("type");
        assertThat(throttled.message()).contains("重试");
        assertThat(result.retryAfterSeconds()).as("被限流条目的等待秒数").isGreaterThanOrEqualTo(1);
        assertThat(executionsOf(MessageType.MESSAGE_REPORT)).isEqualTo(30);
    }

    @Test
    void whitelistedDimensionSkipsRateLimiting() {
        // 缺省配额 120 / 分钟：两批共 200 条同类型消息，dimension=null（白名单）时一条都不该被限
        List<MessageEnvelope> replies = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            replies.add(gateway.pushOne(admin, new MessageGateway.Context(MessageGateway.Transport.HTTP, "t", null,
                    null), msg(String.format("m-%08d", 300 + i), "status.get", null)).replies().get(0));
        }
        assertThat(replies).filteredOn(MessageEnvelope::isOk).as("dimension=null 即白名单，不计数").hasSize(200);
        assertThat(rateCounters).as("不产生任何计数键").isEmpty();
    }

    // ================================================================== 条级：幂等

    @Test
    void storedIdempotencyReplaysFirstReplyAndRejectsChangedPayload() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        handlers.put(MessageType.REG_CODE_ISSUE, (principal, data) -> {
            calls.incrementAndGet();
            return Map.of("code", "wxreg_" + calls.get(), "id", "383000000000000001");
        });

        MessageEnvelope first = pushOne(msg("m-00000041", "reg_code.issue", "{\"label\":\"x\"}"));
        MessageEnvelope replay = pushOne(msg("m-00000041", "reg_code.issue", "{\"label\":\"x\"}"));

        assertThat(first.code()).isZero();
        assertThat(replay.code()).isZero();
        assertThat(data(replay)).as("同 mid 同载荷回放首次回执的业务字段").isEqualTo(data(first));
        assertThat(data(replay).get("code").asText()).isEqualTo("wxreg_1");
        assertThat(replay.mid()).as("回放的 mid / ts / trace_id 属于本次响应").isNotEqualTo(first.mid());
        assertThat(replay.replyTo()).isEqualTo("m-00000041");
        assertThat(calls.get()).as("不重复执行").isEqualTo(1);

        MessageEnvelope changed = pushOne(msg("m-00000041", "reg_code.issue",
                "{\"label\":\"x\",\"account\":\"other\"}"));
        assertThat(changed.code()).isEqualTo(10501);
        assertThat(changed.error().get(0).code()).isEqualTo("DUPLICATE_SUBMIT");
        assertThat(changed.error().get(0).field()).isEqualTo("mid");
        assertThat(calls.get()).isEqualTo(1);

        // 键序 / 空白不同但语义相同的载荷仍视为同一载荷
        JsonNode reordered = msg("m-00000041", "reg_code.issue", "{\"label\":\"x\"}");
        assertThat(data(pushOne(reordered))).isEqualTo(data(first));
    }

    @Test
    void businessFailureRepliesAreReplayedToo() {
        AtomicInteger calls = new AtomicInteger();
        handlers.put(MessageType.ACCOUNT_DELETE, (principal, data) -> {
            calls.incrementAndGet();
            throw new ApiException(ApiCode.NOT_FOUND, "账号不存在: nobody");
        });

        MessageEnvelope first = pushOne(msg("m-00000042", "account.delete", "{\"account\":\"nobody\"}"));
        MessageEnvelope again = pushOne(msg("m-00000042", "account.delete", "{\"account\":\"nobody\"}"));

        assertThat(first.code()).isEqualTo(10400);
        assertThat(first.data()).as("失败回执 data 为 null").isNull();
        assertThat(again.code()).as("确定性失败同样回放").isEqualTo(10400);
        assertThat(again.message()).isEqualTo("账号不存在: nobody");
        assertThat(again.error()).as("回放的是同一条 error[]").isEqualTo(first.error());
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void naturalIdempotencyExecutesEveryTime() {
        AtomicInteger reads = new AtomicInteger();
        handlers.put(MessageType.STATUS_GET, (principal, data) -> Map.of("n", reads.incrementAndGet()));
        MessageGateway.Context clientCtx = new MessageGateway.Context(MessageGateway.Transport.WEBSOCKET,
                "t", client.scope(), null);
        gateway.pushOne(client, clientCtx, msg("m-00000043", "heartbeat.report", "{\"account\":\"wxid_a\"}"));
        gateway.pushOne(client, clientCtx, msg("m-00000043", "heartbeat.report", "{\"account\":\"wxid_a\"}"));

        // 查询同理：同一个 mid 再问一次读到的是当前值，而不是上一次的回执
        List<MessageEnvelope> reads2 = gateway.push(admin, ctx(), List.of(
                msg("m-00000048", "status.get", null), msg("m-00000048", "status.get", null))).replies();

        assertThat(executionsOf(MessageType.HEARTBEAT_REPORT)).isEqualTo(2);
        assertThat(reads2).extracting(MessageEnvelope::code).containsExactly(0, 0);
        assertThat(reads2.stream().map(r -> data(r).path("n").asText())).containsExactly("1", "2");
        assertThat(redisStore.keySet()).as("不存回执的类型不落 mid 回执键").isEmpty();
    }

    @Test
    void systemErrorsAreNotStoredSoTheSameMidCanBeRetried() {
        AtomicInteger calls = new AtomicInteger();
        handlers.put(MessageType.ACCOUNT_DELETE, (principal, data) -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("db down");
            }
            return Map.of("recovered", true);
        });

        MessageEnvelope failed = pushOne(msg("m-00000044", "account.delete", "{\"account\":\"wxid_a\"}"));
        assertThat(failed.code()).as("未预期异常走框架兜底码").isEqualTo(ApiCode.SYSTEM_BUSY.getCode());
        assertThat(data(failed)).isNull();

        MessageEnvelope retried = pushOne(msg("m-00000044", "account.delete", "{\"account\":\"wxid_a\"}"));
        assertThat(retried.code()).isZero();
        assertThat(calls.get()).as("系统错误不留回执，同一个 mid 重试会真正再执行").isEqualTo(2);
    }

    @Test
    void duplicateMidInsideOneBatchReplaysInsteadOfExecutingTwice() {
        AtomicInteger calls = new AtomicInteger();
        handlers.put(MessageType.ACCOUNT_DELETE, (principal, data) -> Map.of("n", calls.incrementAndGet()));

        List<MessageEnvelope> replies = gateway.push(admin, ctx(), List.of(
                msg("m-00000045", "account.delete", "{\"account\":\"a\"}"),
                msg("m-00000045", "account.delete", "{\"account\":\"a\"}"),
                msg("m-00000045", "account.delete", "{\"account\":\"b\"}"))).replies();

        assertThat(replies).extracting(MessageEnvelope::code).containsExactly(0, 0, 10501);
        assertThat(data(replies.get(1))).isEqualTo(data(replies.get(0)));
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void idempotencyScopeSeparatesSubjects() {
        AtomicInteger calls = new AtomicInteger();
        handlers.put(MessageType.ACCOUNT_DELETE, (principal, data) -> Map.of("n", calls.incrementAndGet()));
        MessagePrincipal other = new MessagePrincipal(MessagePrincipal.Kind.ADMIN, "ops2", "admin",
                Map.of("uid", "ops2"), 0);

        pushOne(msg("m-00000046", "account.delete", "{\"account\":\"a\"}"));
        gateway.pushOne(other, new MessageGateway.Context(MessageGateway.Transport.WEBSOCKET, "t", other.scope(),
                null), msg("m-00000046", "account.delete", "{\"account\":\"a\"}"));

        assertThat(calls.get()).as("键是 (主体, mid)：不同主体互不回放").isEqualTo(2);
    }

    @Test
    void oversizedRepliesAreDeduplicatedButNotReplayed() {
        properties.setIdempotencyMaxReplyBytes(200);
        AtomicInteger calls = new AtomicInteger();
        handlers.put(MessageType.ACCOUNT_DELETE, (principal, data) ->
                Map.of("blob", "x".repeat(500), "n", calls.incrementAndGet()));

        pushOne(msg("m-00000047", "account.delete", "{\"account\":\"a\"}"));
        pushOne(msg("m-00000047", "account.delete", "{\"account\":\"a\"}"));

        assertThat(calls.get()).as("超过落盘上限的回执只去重当前这次，不留回执").isEqualTo(2);
    }

    // ================================================================== 运行指标

    @Test
    void everyOutcomeIsReportedToMetrics() {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        gateway.setMetrics(new MessageMetrics(meters));
        try {
            handlers.put(MessageType.ACCOUNT_DELETE, (principal, data) -> Map.of("n", 1));
            MessageGateway.Context clientCtx = new MessageGateway.Context(MessageGateway.Transport.WEBSOCKET,
                    "t", client.scope(), null);
            MessageGateway.Context httpCtx = new MessageGateway.Context(MessageGateway.Transport.HTTP, "t", null, null);

            gateway.pushOne(client, clientCtx, msg("m-00000091", "account.delete", "{\"account\":\"a\"}"));   // 10300
            gateway.pushOne(admin, httpCtx, msg("m-00000092", "account.delete", "{\"account\":\"a\"}"));     // 执行
            gateway.pushOne(admin, httpCtx, msg("m-00000092", "account.delete", "{\"account\":\"a\"}"));     // 回放
            gateway.pushOne(admin, httpCtx, msg("m-00000093", "no_such.type", null));                             // 10102

            assertThat(meters.get(MessageMetrics.EVENT).tag("kind", "forbidden").counter().count()).isEqualTo(1.0);
            assertThat(meters.get(MessageMetrics.EVENT).tag("kind", "idempotent_replay").counter().count()).isEqualTo(1.0);
            assertThat(meters.get(MessageMetrics.PUSH).tags("transport", "websocket", "type", "account.delete",
                    "code", "10300").timer().count()).isEqualTo(1);
            assertThat(meters.get(MessageMetrics.PUSH).tags("transport", "http", "type", "account.delete",
                    "code", "0").timer().count()).as("执行一次 + 回放一次，各是一条回执").isEqualTo(2);
            assertThat(meters.get(MessageMetrics.PUSH).tags("transport", "http", "type", "unknown",
                    "code", "10102").timer().count()).isEqualTo(1);
            assertThat(meters.find(MessageMetrics.PUSH).timers()).hasSize(3);
        } finally {
            gateway.setMetrics(null);        // 单元测试的其它用例不受影响（回到空操作）
            meters.close();
        }
    }

    // ================================================================== 处理器结果

    @Test
    void handlerResultsAreNormalized() {
        handlers.put(MessageType.ACCOUNT_DELETE, (principal, data) -> null);
        handlers.put(MessageType.DELIVERY_REDELIVER, (principal, data) -> "383840559527948288");
        handlers.put(MessageType.TASK_LIST, (principal, data) -> Map.of("list", List.of(Map.of(
                "id", "1", "payload", "{\"a\":1}", "result", "plain", "target", "filehelper"))));
        handlers.put(MessageType.TASK_CANCEL, (principal, data) ->
                ApiResponse.partialSuccess(Map.of("cancelled", 1),
                        List.of(ApiError.of("task_id", "STATE_CONFLICT", "任务状态冲突", "1"))));

        MessageEnvelope empty = pushOne(msg("m-00000051", "account.delete", "{\"account\":\"a\"}"));
        assertThat(data(empty)).as("归一化 3：无返回值 → {}").isEqualTo(mapper.createObjectNode());

        MessageEnvelope scalar = pushOne(msg("m-00000052", "delivery.redeliver", "{\"delivery_id\":\"1\"}"));
        assertThat(data(scalar).get("value").asText()).as("归一化 2：裸标量包成对象").isEqualTo("383840559527948288");

        MessageEnvelope tasks = pushOne(msg("m-00000053", "task.list", null));
        JsonNode row = data(tasks).get("list").get(0);
        assertThat(row.get("payload").isObject()).as("归一化 7：payload 还原为 JSON 对象").isTrue();
        assertThat(row.get("result").asText()).as("非 JSON 的字符串原样保留").isEqualTo("plain");

        MessageEnvelope partial = pushOne(msg("m-00000054", "task.cancel", "{\"task_id\":\"1\"}"));
        assertThat(partial.code()).as("处理器返回的 ApiResponse 原样成为回执").isEqualTo(10700);
        assertThat(partial.error()).hasSize(1);
        assertThat(data(partial).get("cancelled").asInt()).as("10700 的 data 与 error 并存").isEqualTo(1);
    }

    @Test
    void bindingAndBusinessErrorsUseFrameworkEnvelopes() {
        handlers.put(MessageType.ACCOUNT_CREATE, (principal, data) -> data.bind(Sample.class));
        handlers.put(MessageType.ACCOUNT_GET, (principal, data) -> {
            throw MessageCodec.error(ApiCode.PARAM_MISSING, "PARAM_MISSING", "account", "account 必填", null);
        });
        handlers.put(MessageType.STATUS_GET, (principal, data) -> {
            throw new HttpMessageNotReadableException("bad", new IllegalStateException("x"));
        });

        MessageEnvelope invalid = pushOne(msg("m-00000061", "account.create", "{\"name\":\"\"}"));
        assertThat(invalid.code()).isEqualTo(10100);
        assertThat(invalid.error()).hasSize(1);
        assertThat(invalid.error().get(0).field()).isEqualTo("name");
        assertThat(invalid.error().get(0).message()).isEqualTo("name 不能为空");

        MessageEnvelope missing = pushOne(msg("m-00000062", "account.get", null));
        assertThat(missing.code()).isEqualTo(10101);
        assertThat(missing.error().get(0).field()).isEqualTo("account");

        MessageEnvelope unreadable = pushOne(msg("m-00000063", "status.get", null));
        assertThat(unreadable.code()).isEqualTo(10103);
    }

    @Test
    void batchRunsInOrderAndLaterMessagesSeeEarlierOnes() {
        handlers.put(MessageType.ACCOUNT_CREATE, (principal, data) -> {
            sharedState.put("created", "yes");
            return Map.of("done", true);
        });
        handlers.put(MessageType.ACCOUNT_DELETE, (principal, data) ->
                Map.of("saw", String.valueOf(sharedState.get("created"))));

        List<MessageEnvelope> replies = gateway.push(admin, ctx(), List.of(
                msg("m-00000071", "account.delete", null),
                msg("m-00000072", "account.create", "{\"name\":\"a\"}"),
                msg("m-00000073", "account.delete", null))).replies();

        assertThat(data(replies.get(0)).get("saw").asText()).isEqualTo("null");
        assertThat(data(replies.get(2)).get("saw").asText()).as("批内顺序执行").isEqualTo("yes");
    }

    @Test
    void replyHeaderFieldsFollowTheEnvelopeContract() {
        MessageEnvelope reply = pushOne(msg("m-00000081", "status.get", null));

        assertThat(reply.v()).isEqualTo(1);
        assertThat(reply.mid()).matches(ULID);
        assertThat(reply.type()).isEqualTo("status.get");
        assertThat(reply.ts()).matches(Pattern.compile("^[0-9]{13}$"));
        assertThat(reply.traceId()).isEqualTo("trace-0001");
        assertThat(reply.replyTo()).isEqualTo("m-00000081");
        assertThat(reply.code()).isZero();
        assertThat(reply.message()).as("成功文案取自框架 ApiResponse").isEqualTo(ApiResponse.success().getMessage());
        assertThat(reply.seq()).isNull();
        assertThat(reply.isReply()).isTrue();
        assertThat(reply.isOk()).isTrue();
    }

    @Test
    void summaryErrorsPointToTheFailedRequests() {
        List<JsonNode> batch = List.of(
                msg("m-00000091", "status.get", null),
                msg("m-00000092", "no_such.type", null),
                msg("m-00000093", "status.get", null),
                mapper.createObjectNode().put("mid", "m-00000094").put("type", "status.get").put("ts", "12"));

        List<ApiError> summary = MessageGateway.summaryErrors(gateway.push(admin, ctx(), batch).replies());

        assertThat(summary).hasSize(2);
        assertThat(summary.get(0).field()).as("指向请求下标").isEqualTo("messages[1]");
        assertThat(summary.get(0).code()).isEqualTo("UNKNOWN_TYPE");
        assertThat(summary.get(0).rejectedValue()).isEqualTo("m-00000092");
        assertThat(summary.get(1).field()).isEqualTo("messages[3]");
        assertThat(summary.get(1).code()).isEqualTo("FORMAT_INVALID");
    }
}
