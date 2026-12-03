package com.wechat.sync.server.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import fun.commons.framework4j.ratelimit.config.RateLimitProperties;
import fun.commons.framework4j.ratelimit.service.RateLimitService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.config.annotation.InterceptorRegistration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * REST 字节端点严格档的拦截器逻辑单测（API_DESIGN §9）：blob PUT 每 IP 每分钟 60 次，
 * 桶用固定值 {@code /v1/blobs/}（内容寻址下按 URI 分桶等于不限）。
 *
 * <p>旧 REST 接口拆除（2026-12-03）后这里只剩这一档：订阅域的 600 档、上报族的 30 / 6 档随端点一起下线，
 * 消息化接口（{@code /v1/push}、{@code /v1/pull}、{@code /v1/ws}）按「消息类型 / 流」逐条限流
 * （{@code MessageRateLimiter}），不归本拦截器。框架侧 {@code whitelist-paths} 的消费在框架
 * {@code RateLimitInterceptor}——不归本测试。
 *
 * <p>限流维度 = 客户端 IP（本配置类 javadoc 既定偏差）；测试用非白名单 IP（203.0.113.9，TEST-NET-3）
 * 计数，豁免用例显式走白名单值。
 */
@ExtendWith(MockitoExtension.class)
class QuotaConfigTest {

    private static final String COUNTING_IP = "203.0.113.9";
    private static final String BLOB_BUCKET_KEY = "wxsync:ip:" + COUNTING_IP + ":/v1/blobs/";
    private static final long SIXTY_SECONDS = 60_000L;

    @Mock private RateLimitService rateLimitService;

    private RateLimitQuotaConfig.QuotaInterceptor interceptor;
    private RateLimitProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        properties = new RateLimitProperties();
        properties.setKeyPrefix("wxsync");
        properties.setIncludeHeaders(true);
        properties.setWhitelistIps(List.of("127.0.0.1", "::1"));
        interceptor = new RateLimitQuotaConfig.QuotaInterceptor(
                rateLimitService, properties, objectMapper, "traceId");
    }

    @AfterEach
    void clearMdc() {
        MDC.remove("traceId");
    }

    /** 核心锚：blob PUT 60/min，桶 = 固定 {@code /v1/blobs/} 而非完整 URI。 */
    @Test
    void blobPutGets60PerMinuteAgainstTheFixedBucketKey() throws Exception {
        given(rateLimitService.tryAcquire(anyString(), anyInt(), anyLong())).willReturn(allowed(60));

        boolean pass = interceptor.preHandle(get("/v1/blobs/" + "a".repeat(64), "PUT"), response(), handler());

        assertThat(pass).as("配额内放行").isTrue();
        verify(rateLimitService).tryAcquire(BLOB_BUCKET_KEY, 60, SIXTY_SECONDS);
    }

    /** 不同 sha256 的 PUT 命中同一只桶（固定桶的语义本体）。 */
    @Test
    void differentShaValuesShareOneBucket() throws Exception {
        given(rateLimitService.tryAcquire(anyString(), anyInt(), anyLong())).willReturn(allowed(60));

        interceptor.preHandle(get("/v1/blobs/" + "a".repeat(64), "PUT"), response(), handler());
        interceptor.preHandle(get("/v1/blobs/" + "b".repeat(64), "PUT"), response(), handler());

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(rateLimitService, org.mockito.Mockito.times(2)).tryAcquire(key.capture(), anyInt(), anyLong());
        assertThat(key.getAllValues()).containsExactly(BLOB_BUCKET_KEY, BLOB_BUCKET_KEY);
    }

    /** blob GET（放行给框架缺省档）、消息化入口、Actuator、其它方法——都不进自建配额，零交互。 */
    @Test
    void everythingButABlobPutStaysOnTheDefaultTierWithoutSelfQuotaInteraction() throws Exception {
        assertThat(interceptor.preHandle(get("/v1/blobs/" + "a".repeat(64), "GET"), response(), handler())).isTrue();
        assertThat(interceptor.preHandle(get("/v1/blobs/" + "a".repeat(64), "DELETE"), response(), handler())).isTrue();
        assertThat(interceptor.preHandle(get("/v1/blobs", "PUT"), response(), handler())).isTrue();
        assertThat(interceptor.preHandle(get("/v1/push", "POST"), response(), handler())).isTrue();
        assertThat(interceptor.preHandle(get("/v1/pull", "POST"), response(), handler())).isTrue();
        assertThat(interceptor.preHandle(get("/actuator/metrics", "GET"), response(), handler())).isTrue();
        verifyNoInteractions(rateLimitService);
    }

    /** 注册口径：只挂 {@code /v1/blobs/*}，登记的就是上面测的那一个拦截器类型。 */
    @Test
    void registrationIsPinnedToTheBlobPathOnly() {
        InterceptorRegistry registry = mock(InterceptorRegistry.class);
        List<InterceptorRegistration> registrations = new ArrayList<>();
        List<Object> interceptors = new ArrayList<>();
        doAnswer(invocation -> {
            interceptors.add(invocation.getArgument(0));
            InterceptorRegistration registration = spy(new InterceptorRegistration(invocation.getArgument(0)));
            registrations.add(registration);
            return registration;
        }).when(registry).addInterceptor(any());

        config(rateLimitService, properties).addInterceptors(registry);

        assertThat(interceptors).singleElement()
                .isInstanceOf(RateLimitQuotaConfig.QuotaInterceptor.class);
        assertThat(registrations).hasSize(1);
        verify(registrations.get(0)).addPathPatterns("/v1/blobs/*");
    }

    /** 框架的限流模块不在（无 RateLimitService / Properties）时不注册，blob PUT 退回框架缺省档。 */
    @Test
    void nothingIsRegisteredWhenTheFrameworkRateLimitModuleIsAbsent() {
        InterceptorRegistry registry = mock(InterceptorRegistry.class);

        config(null, properties).addInterceptors(registry);
        config(rateLimitService, null).addInterceptors(registry);

        verify(registry, never()).addInterceptor(any());
    }

    /** 客户端 IP：XFF 首段 → X-Real-IP → remoteAddr（与框架 RateLimitKeyResolver 同序）。 */
    @Test
    void clientIpIsResolvedFromForwardedHeadersFirst() throws Exception {
        given(rateLimitService.tryAcquire(anyString(), anyInt(), anyLong())).willReturn(allowed(60));

        MockHttpServletRequest forwarded = get("/v1/blobs/" + "a".repeat(64), "PUT");
        forwarded.setRemoteAddr("127.0.0.1");                           // 本在白名单里
        forwarded.addHeader("X-Forwarded-For", COUNTING_IP + ", 10.0.0.1");
        interceptor.preHandle(forwarded, response(), handler());
        verify(rateLimitService).tryAcquire(eq(BLOB_BUCKET_KEY), anyInt(), anyLong());

        MockHttpServletRequest realIp = get("/v1/blobs/" + "a".repeat(64), "PUT");
        realIp.setRemoteAddr("10.0.0.9");
        realIp.addHeader("X-Real-IP", "198.51.100.7");
        interceptor.preHandle(realIp, response(), handler());
        verify(rateLimitService).tryAcquire(eq("wxsync:ip:198.51.100.7:/v1/blobs/"), anyInt(), anyLong());
    }

    /** 白名单 IP（缺省含 127.0.0.1/::1，本机自测豁免）不消耗配额——直接放行。 */
    @Test
    void whitelistedIpBypassesTheQuota() throws Exception {
        assertThat(interceptor.preHandle(
                getFrom("/v1/blobs/" + "a".repeat(64), "PUT", "127.0.0.1"), response(), handler())).isTrue();
        assertThat(interceptor.preHandle(
                getFrom("/v1/blobs/" + "a".repeat(64), "PUT", "::1"), response(), handler())).isTrue();
        verifyNoInteractions(rateLimitService);
    }

    /** 超限 → 返回 false + HTTP 429 + 信封 code 10500 + 四个限流头 + X-Trace-Id 回显。 */
    @Test
    void blockedPutWrites429EnvelopeWithHeaders() throws Exception {
        long resetAt = System.currentTimeMillis() + 120_000L;
        given(rateLimitService.tryAcquire(anyString(), anyInt(), anyLong()))
                .willReturn(new RateLimitService.AcquireResult(false, 0, 60, resetAt));

        MockHttpServletResponse response = response();
        MDC.put("traceId", "t-abc-123");

        boolean pass = interceptor.preHandle(get("/v1/blobs/" + "a".repeat(64), "PUT"), response, handler());

        assertThat(pass).as("超限拦截").isFalse();
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getContentAsString()).contains("\"code\":10500", "请求过于频繁");
        assertThat(response.getHeader("X-RateLimit-Limit")).isEqualTo("60");
        assertThat(response.getHeader("X-RateLimit-Remaining")).isEqualTo("0");
        assertThat(response.getHeader("X-RateLimit-Reset")).isEqualTo(String.valueOf(resetAt / 1000));
        assertThat(response.getHeader("X-Trace-Id")).as("trace_id 双通道：头回显").isEqualTo("t-abc-123");
        assertThat(Long.parseLong(response.getHeader("Retry-After")))
                .as("Retry-After 由 resetAtMs 推导（1..120s 合理区间）")
                .isBetween(1L, 120L);
    }

    /** handler 非 HandlerMethod（静态资源等）→ 直接放行，零配额交互。 */
    @Test
    void nonHandlerMethodPassesThrough() throws Exception {
        assertThat(interceptor.preHandle(get("/v1/blobs/" + "a".repeat(64), "PUT"),
                response(), new Object())).isTrue();
        verifyNoInteractions(rateLimitService);
    }

    /** includeHeaders=false 时 429 仍拦但不写观测头（信封与状态码不变）。 */
    @Test
    void rateLimitHeadersAreOptionalBehindIncludeHeadersFlag() throws Exception {
        properties.setIncludeHeaders(false);
        given(rateLimitService.tryAcquire(anyString(), anyInt(), anyLong()))
                .willReturn(new RateLimitService.AcquireResult(false, 0, 60,
                        System.currentTimeMillis() + 30_000L));

        MockHttpServletResponse response = response();
        assertThat(interceptor.preHandle(get("/v1/blobs/" + "a".repeat(64), "PUT"), response, handler())).isFalse();
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("X-RateLimit-Limit")).isNull();
        assertThat(response.getHeader("Retry-After")).isNull();
        assertThat(response.getContentAsString()).contains("10500");
    }

    // ------------------------------------------------------------ 夹具

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        given(provider.getIfAvailable()).willReturn(value);
        return provider;
    }

    private static RateLimitQuotaConfig config(RateLimitService service, RateLimitProperties properties) {
        return new RateLimitQuotaConfig(provider(service), provider(properties), new ObjectMapper(), "traceId");
    }

    private MockHttpServletRequest get(String uri, String method) {
        return getFrom(uri, method, COUNTING_IP);
    }

    private MockHttpServletRequest getFrom(String uri, String method, String remoteAddr) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod(method);
        request.setRequestURI(uri);
        request.setRemoteAddr(remoteAddr);
        return request;
    }

    private MockHttpServletResponse response() {
        return new MockHttpServletResponse();
    }

    private HandlerMethod handler() {
        return mock(HandlerMethod.class);
    }

    private RateLimitService.AcquireResult allowed(int limit) {
        return new RateLimitService.AcquireResult(true, 1, limit,
                System.currentTimeMillis() + 60_000L);
    }
}
