package com.wechat.sync.server.msg;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 消息化接口的两项配套（MESSAGE_API_DESIGN §8、§9）：
 * <ul>
 *   <li>旧 REST 同步接口已拆除（2026-12-03，与 wxbot-helper 联调通过之后）——原路由一律 404，带不带令牌、
 *       换不换方法都一样，响应里不再有业务信封，也不再带 {@code Deprecation} / {@code Link} / {@code Sunset}；
 *       Swagger UI 随之一起下线；没匹配上入口的请求框架会记一行日志（README 里让人从那里查还有谁在打旧地址）；</li>
 *   <li>运行指标经 Actuator 读取——{@code /actuator/**} 只对管理员开放，指标按 type / stream 打标签。</li>
 * </ul>
 */
@SpringBootTest(properties = "spring.test.context.failure.threshold=2")
@AutoConfigureMockMvc
class MessageOpsIntegrationTest extends MessageIntegrationSupport {

    /** 管理台固定串兑换成 JWT 时用的主体（= AdminUiStaticTokenService.STATIC_UID，那边是包级可见，这里写字面量）。 */
    private static final String STATIC_TOKEN_UID = "admin-ui-static";

    @AfterEach
    void cleanup() throws SQLException {
        purge();
    }

    // ================================================================== 旧 REST 端点已拆除

    /**
     * 拆除前的全部路由（取自当时各 Controller 的 {@code @*Mapping}）。路径参数用不会命中的占位值：
     * 请求根本到不了业务层，值是什么无所谓。
     */
    static Stream<Arguments> legacyRoutes() {
        return Stream.of(
                // 自助认证 / 上报 / 运行状态
                legacy("POST", "/v1/auth/register"), legacy("POST", "/v1/auth/refresh"),
                legacy("POST", "/v1/reports/messages"), legacy("POST", "/v1/reports/relations"),
                legacy("POST", "/v1/reports/heartbeats"), legacy("GET", "/v1/status"),
                // 账号 / 注册码
                legacy("POST", "/v1/accounts"), legacy("GET", "/v1/accounts"),
                legacy("GET", "/v1/accounts/wxid_gone_0001"), legacy("DELETE", "/v1/accounts/wxid_gone_0001"),
                legacy("POST", "/v1/accounts/wxid_gone_0001/tokens"),
                legacy("POST", "/v1/reg-codes"), legacy("GET", "/v1/reg-codes"), legacy("DELETE", "/v1/reg-codes/1"),
                // 任务 / 执行历史 / 计划
                legacy("POST", "/v1/tasks"), legacy("GET", "/v1/tasks"), legacy("POST", "/v1/tasks/claim"),
                legacy("POST", "/v1/tasks/1/complete"), legacy("POST", "/v1/tasks/1/fail"),
                legacy("POST", "/v1/tasks/1/renew"), legacy("POST", "/v1/tasks/1/cancel"),
                legacy("POST", "/v1/tasks/1/reset"), legacy("GET", "/v1/task-runs"),
                legacy("POST", "/v1/task-schedules"), legacy("GET", "/v1/task-schedules"),
                legacy("GET", "/v1/task-schedules/1"), legacy("PUT", "/v1/task-schedules/1"),
                // 消费者 / 订阅 / 投递
                legacy("POST", "/v1/consumers"), legacy("GET", "/v1/consumers"), legacy("DELETE", "/v1/consumers/1"),
                legacy("POST", "/v1/subscriptions"), legacy("GET", "/v1/subscriptions"),
                legacy("GET", "/v1/subscriptions/1"), legacy("PUT", "/v1/subscriptions/1"),
                legacy("DELETE", "/v1/subscriptions/1"), legacy("GET", "/v1/subscriptions/1/messages"),
                legacy("POST", "/v1/subscriptions/1/ack"), legacy("POST", "/v1/subscriptions/1/nack"),
                legacy("GET", "/v1/subscriptions/1/deliveries"), legacy("POST", "/v1/subscriptions/1/requeue-dead"),
                legacy("POST", "/v1/subscriptions/deliveries/1/redeliver"),
                // 查询
                legacy("GET", "/v1/chats"), legacy("GET", "/v1/messages"), legacy("POST", "/v1/messages/search"),
                legacy("GET", "/v1/messages/1"), legacy("GET", "/v1/contacts"),
                legacy("GET", "/v1/groups/msgit_gone@chatroom/members"), legacy("GET", "/v1/attachments/1"),
                legacy("GET", "/v1/statistics/dedup"), legacy("GET", "/v1/statistics/daily"),
                legacy("GET", "/v1/ingest-batches"));
    }

    private static Arguments legacy(String method, String path) {
        return Arguments.of(method, path);
    }

    /** 带有效 admin 令牌访问：路由不存在就是 404，不因令牌有效而变成别的，也不带任何废弃头。 */
    @ParameterizedTest(name = "{0} {1} 已拆除")
    @MethodSource("legacyRoutes")
    void legacyRestRouteIsGoneEvenForAnAdmin(String method, String path) throws Exception {
        String admin = admin();
        MvcResult result = perform(request(method, path).header(HttpHeaders.AUTHORIZATION, bearer(admin)));

        assertThat(result.getResponse().getStatus()).as("%s %s", method, path).isEqualTo(404);
        assertThat(result.getResponse().getHeader("Deprecation")).as("废弃头随端点一起下线").isNull();
        assertThat(result.getResponse().getHeader("Link")).isNull();
        assertThat(result.getResponse().getHeader("Sunset")).isNull();
    }

    /** 不带令牌 / 令牌无效：先是路由不存在（404），而不是 10200 / 10001——没有东西可供鉴权。 */
    @Test
    void legacyRestRouteIsNotFoundRatherThanUnauthorizedOrBusy() throws Exception {
        for (String auth : new String[]{null, "Bearer not-a-jwt-token"}) {
            for (MockHttpServletRequestBuilder builder : List.of(
                    MockMvcRequestBuilders.get("/v1/accounts"),
                    MockMvcRequestBuilders.post("/v1/tasks/claim").contentType("application/json").content("{}"),
                    MockMvcRequestBuilders.post("/v1/reports/messages").contentType("application/json")
                            .content("{\"account\":\"wxid_msgit_gone\",\"chats\":[]}"))) {
                if (auth != null) {
                    builder.header(HttpHeaders.AUTHORIZATION, auth);
                }
                MvcResult result = perform(builder);
                assertThat(result.getResponse().getStatus()).as("auth=%s %s", auth, builder).isEqualTo(404);
                assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                        .as("不得回 10001「系统繁忙」——已拆除不是故障").doesNotContain("10001");
            }
        }
    }

    /** 换个方法打已拆除的路径同样是 404（不是 405：连路径带方法整张映射表都没了）。 */
    @Test
    void legacyRestPathHasNoMappingLeftForAnyMethod() throws Exception {
        String admin = bearer(admin());
        for (MockHttpServletRequestBuilder builder : List.of(
                MockMvcRequestBuilders.get("/v1/tasks/claim"),
                MockMvcRequestBuilders.put("/v1/accounts"),
                MockMvcRequestBuilders.patch("/v1/subscriptions/1"),
                MockMvcRequestBuilders.delete("/v1/reports/messages"))) {
            MvcResult result = perform(builder.header(HttpHeaders.AUTHORIZATION, admin));
            assertThat(result.getResponse().getStatus()).as("%s", builder).isEqualTo(404);
        }
    }

    /** Swagger UI 随旧 REST 接口一起下线（springdoc 依赖已移除）：文档端点与页面都是 404。 */
    @Test
    void swaggerUiIsGoneTogetherWithTheRestApi() throws Exception {
        for (String path : List.of("/v3/api-docs", "/v3/api-docs/swagger-config", "/swagger-ui.html",
                "/swagger-ui/index.html")) {
            assertThat(perform(MockMvcRequestBuilders.get(path)).getResponse().getStatus())
                    .as("%s", path).isEqualTo(404);
        }
    }

    /**
     * 没匹配上入口的请求有一行日志可查。服务端不记成功请求的访问日志，但框架的全局异常处理器会给每个
     * 「资源不存在」记一条 WARN（{@code [资源不存在] <方法> <路径>}，带 trace id，不含查询串）——拆掉旧接口
     * 之后还有没有程序在打旧地址，从这里看（README §7）。这条用例把这件「本来就有」的事钉住：
     * 框架升级后不再记了，这里会先红。不另写访问日志过滤器：那只会让每个 404 多打一行。
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void unmatchedRoutesAreLoggedByTheFramework(CapturedOutput output) throws Exception {
        String path = "/v1/gone-" + System.nanoTime();

        assertThat(perform(MockMvcRequestBuilders.get(path).queryParam("token", "must-not-be-logged")).getResponse()
                .getStatus()).isEqualTo(404);

        String logged = output.getOut() + output.getErr();
        assertThat(logged).as("方法 + 路径（框架记的路径不带开头的斜杠）")
                .contains("[资源不存在] GET " + path.substring(1));
        assertThat(logged).as("查询串不进日志（管理台深链把令牌放在 ?token= 里）").doesNotContain("must-not-be-logged");
    }

    /** 留下来的入口照常可达：消息化三件套 + blob 字节通道 + 管理台。 */
    @Test
    void theSurvivingEntrypointsAreStillRouted() throws Exception {
        String admin = bearer(admin());
        assertThat(pushData(admin, "status.get", (String) null).isObject()).as("/v1/push").isTrue();
        assertThat(pull(admin, "{\"stream\":\"event\",\"wait_ms\":0}").path("code").asInt(-1))
                .as("/v1/pull").isZero();
        MvcResult ws = perform(MockMvcRequestBuilders.get("/v1/ws").header(HttpHeaders.AUTHORIZATION, admin));
        assertThat(ws.getResponse().getStatus()).as("/v1/ws 有路由（握手结果另见 WebSocket 用例）").isNotEqualTo(404);

        MvcResult blob = perform(MockMvcRequestBuilders.get("/v1/blobs/" + "0".repeat(64))
                .header(HttpHeaders.AUTHORIZATION, admin));
        assertThat(blob.getResponse().getStatus()).as("blob GET 有路由").isEqualTo(200);
        assertThat(objectMapper.readTree(blob.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("code").asInt(-1)).as("blob 不存在 → 10400，说明请求进到了业务层").isEqualTo(10400);
        assertThat(perform(MockMvcRequestBuilders.get("/admin/index.html")).getResponse().getStatus()).isEqualTo(200);
    }

    // ================================================================== 运维端点

    @Test
    void opsEndpointsAreClosedToEveryButAdmins() throws Exception {
        MvcResult anonymous = perform(GET("/actuator/metrics"));
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);
        JsonNode body = objectMapper.readTree(anonymous.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body.path("code").asInt()).isEqualTo(10200);
        List<String> fields = new ArrayList<>();
        body.fieldNames().forEachRemaining(fields::add);
        List<String> business = new ArrayList<>();
        pushRaw(null, "{\"messages\":[]}").fieldNames().forEachRemaining(business::add);   // /v1/push 的批级 10200
        assertThat(fields).as("与业务接口的失败信封同一组字段").isEqualTo(business);
        assertThat(fields).contains("code", "message", "data", "trace_id", "timestamp");
        assertThat(body.path("data").isNull()).isTrue();
        assertThat(body.path("fail").asBoolean()).isTrue();
        assertThat(anonymous.getResponse().getHeader("X-Trace-Id")).isNotBlank();

        assertThat(perform(GET("/actuator/health")).getResponse().getStatus()).as("health 同样不匿名开放").isEqualTo(401);

        MvcResult invalid = perform(GET("/actuator/metrics").header(HttpHeaders.AUTHORIZATION, "Bearer not.a.token"));
        assertThat(invalid.getResponse().getStatus()).isEqualTo(401);
        assertThat(objectMapper.readTree(invalid.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("code").asInt()).as("令牌无效：与 /v1/push 同一套码").isGreaterThanOrEqualTo(10200);

        MvcResult client = perform(GET("/actuator/metrics").header(HttpHeaders.AUTHORIZATION, client().bearer()));
        assertThat(client.getResponse().getStatus()).as("client 令牌不是管理员").isEqualTo(403);
        assertThat(objectMapper.readTree(client.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("code").asInt()).isEqualTo(10300);
    }

    @Test
    void onlyHealthAndMetricsAreExposed() throws Exception {
        String admin = bearer(admin());
        assertThat(perform(GET("/actuator/health").header(HttpHeaders.AUTHORIZATION, admin)).getResponse().getStatus())
                .isEqualTo(200);
        assertThat(perform(GET("/actuator/metrics").header(HttpHeaders.AUTHORIZATION, admin)).getResponse().getStatus())
                .isEqualTo(200);
        // 发现页：除 self 之外只有 health 与 metrics（各多一个带路径参数的链接）
        JsonNode links = get("/actuator", admin).path("_links");
        List<String> exposed = new ArrayList<>();
        links.fieldNames().forEachRemaining(exposed::add);
        assertThat(exposed).contains("self", "metrics", "health")
                .doesNotContain("env", "beans", "configprops", "loggers", "heapdump", "threaddump", "mappings",
                        "scheduledtasks", "conditions", "shutdown", "caches", "sessions", "flyway", "liquibase");
        for (String closed : new String[]{"/actuator/env", "/actuator/beans", "/actuator/configprops",
                "/actuator/loggers", "/actuator/heapdump", "/actuator/threaddump", "/actuator/mappings",
                "/actuator/scheduledtasks", "/actuator/conditions"}) {
            assertThat(perform(GET(closed).header(HttpHeaders.AUTHORIZATION, admin)).getResponse().getStatus())
                    .as(closed).isEqualTo(404);
        }
    }

    @Test
    void metricsAreTaggedByTypeAndStreamAndReadableByAdminJwtOrConsoleToken() throws Exception {
        String admin = bearer(admin());
        pushData(admin, "status.get", (String) null);
        pushData(admin, "status.get", (String) null);
        pushOne(admin, "no_such.type", "{\"x\":1}");
        pullData(admin, "{\"stream\":\"event\",\"wait_ms\":0}");

        JsonNode names = get("/actuator/metrics", admin).path("names");
        List<String> listed = new ArrayList<>();
        names.forEach(n -> listed.add(n.asText()));
        assertThat(listed).contains("wxsync.msg.push", "wxsync.msg.pull", "wxsync.msg.push.percentile",
                "wxsync.msg.ws.connections", "wxsync.msg.ws.sessions");

        JsonNode pushes = get("/actuator/metrics/wxsync.msg.push?tag=type:status.get&tag=code:0", admin);
        assertThat(measurement(pushes, "COUNT")).isGreaterThanOrEqualTo(2.0);
        assertThat(listed).as("总表外的类型不成为标签值：计时器只按类型总表的名字出现")
                .doesNotContain("wxsync.msg.push.no_such.type");
        assertThat(measurement(get("/actuator/metrics/wxsync.msg.push?tag=type:unknown&tag=code:10102", admin), "COUNT"))
                .isGreaterThanOrEqualTo(1.0);
        assertThat(measurement(get("/actuator/metrics/wxsync.msg.pull?tag=stream:event&tag=empty:true", admin), "COUNT"))
                .isGreaterThanOrEqualTo(1.0);
        assertThat(measurement(get("/actuator/metrics/wxsync.msg.push.percentile?tag=type:status.get&tag=code:0&tag=phi:0.99",
                admin), "VALUE")).isGreaterThanOrEqualTo(0.0);

        // 管理台固定串同样是管理员凭据
        assertThat(get("/actuator/health", "Bearer wxbot-admin-2026").path("status").asText()).isEqualTo("UP");
    }

    // ================================================================== 管理台固定串的会话自愈

    /**
     * 同一个主体在别处又签了一枚（另一个服务实例，或对着同一个 Redis 跑集成测试的 JVM）：框架的会话是
     * 「一个主体同时只有一枚有效」，缓存的那枚会被判 10205「账号已在别处登录」。2026-11-28 实测——只查会话键在不在
     * 的时候，这个进程的管理台会一直被挡在外面，直到重启。现在对不上 nonce 就当场重签，固定串照常可用。
     */
    @Test
    void staticTokenRecoversWhenAnotherTokenWasIssuedForTheSameSubject() {
        String viaStatic = "Bearer wxbot-admin-2026";
        assertThat(get("/actuator/health", viaStatic).path("status").asText()).isEqualTo("UP");

        tokenService.issueAdminToken(STATIC_TOKEN_UID, null);

        JsonNode after = get("/actuator/health", viaStatic);
        assertThat(after.has("code")).as("没被框架拦下（拦下的回执带 code）: %s", after).isFalse();
        assertThat(after.path("status").asText()).isEqualTo("UP");
    }

    private static double measurement(JsonNode detail, String statistic) {
        for (JsonNode m : detail.path("measurements")) {
            if (statistic.equals(m.path("statistic").asText())) {
                return m.path("value").asDouble();
            }
        }
        return Double.NaN;
    }

    /** 请求构造器（不用静态导入：会遮蔽基类里同名的 {@code get(path, auth)} / {@code post(path, auth, body)} 助手）。 */
    private static MockHttpServletRequestBuilder GET(String path) {
        return MockMvcRequestBuilders.get(path);
    }

    private static MockHttpServletRequestBuilder request(String method, String path) {
        return MockMvcRequestBuilders.request(HttpMethod.valueOf(method), path);
    }

    private MvcResult perform(MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request.with(localIp())).andReturn();
    }
}
