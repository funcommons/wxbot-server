package com.wechat.sync.server.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.ratelimit.config.RateLimitProperties;
import fun.commons.framework4j.ratelimit.service.RateLimitService;
import fun.commons.framework4j.web.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;

/**
 * REST 字节端点的严格档限流（API_DESIGN §9）：目前只剩 blob PUT 一档——每 IP 每分钟 60 次。
 *
 * <p>消息化接口（{@code /v1/push}、{@code /v1/pull}、{@code /v1/ws}）不在这里：它们按「消息类型 / 流」
 * 逐条限流（{@code MessageRateLimiter}，配额在 {@code MessageType} 目录里），在 yml 的
 * {@code whitelist-paths} 里放行出框架的按 URL 缺省档。剩下的 REST 入口里，blob GET 走框架缺省档
 * （120 次/分钟每 IP，与 yml {@code default-limit} 同值），不另配。
 *
 * <p><b>用的仍是框架真实机制</b>：{@link RateLimitService#tryAcquire}（framework4j-rate-limit 的
 * Lua 滑动窗口，Redis 故障时框架内建放行兜底）。框架的 {@code RateLimitInterceptor} 继续挂在
 * {@code /**} 上提供缺省档，本拦截器只在 PUT {@code /v1/blobs/*} 上叠加 60 档；被限流响应与框架同款：
 * HTTP 429 + 信封 code 10500 + {@code Retry-After} / {@code X-RateLimit-Limit|Remaining|Reset}。
 *
 * <p><b>维度偏差（已记 PROGRESS）</b>：框架 scope {@code user} 只认 {@code X-User-Id} 请求头
 * （RateLimitKeyResolver 源码；javadoc 说取 TokenContext uid，1.10.0 实现<b>没有</b>），
 * {@code @RateLimit.key} 的 SpEL 在 1.10.0 的拦截器里<b>未被消费</b>——「每账号 / 每令牌」维度
 * 框架不可用，取最近似维度<b>客户端 IP</b>（XFF 首段 → X-Real-IP → remoteAddr，与
 * RateLimitKeyResolver 同序）。blob PUT 的 key 用固定桶 {@code /v1/blobs/} 而非 requestURI：
 * 框架 key 含 URI，内容寻址下每个 sha256 各一桶，60/min 形同虚设。
 *
 * <p><b>豁免口径与框架一致</b>：复用 {@code framework4j.rate-limit.whitelist-ips}（缺省含
 * 127.0.0.1/::1，本机自测与集成测试不消耗配额；生产 profile 置空才会真正计数）。
 */
@Slf4j
@Configuration
public class RateLimitQuotaConfig implements WebMvcConfigurer {

    private static final int BLOB_PUT_PER_MINUTE = 60;
    /** blob PUT 的固定桶前缀（内容寻址下按 URI 分桶等于不限）。 */
    private static final String BLOB_BUCKET = "/v1/blobs/";
    private static final long WINDOW_MS = 60_000L;

    private final ObjectProvider<RateLimitService> rateLimitService;
    private final ObjectProvider<RateLimitProperties> rateLimitProperties;
    private final ObjectMapper objectMapper;
    private final String mdcKey;

    public RateLimitQuotaConfig(ObjectProvider<RateLimitService> rateLimitService,
                                ObjectProvider<RateLimitProperties> rateLimitProperties,
                                ObjectMapper objectMapper,
                                @Value("${framework4j.api.trace.mdc-key:traceId}") String mdcKey) {
        this.rateLimitService = rateLimitService;
        this.rateLimitProperties = rateLimitProperties;
        this.objectMapper = objectMapper;
        this.mdcKey = mdcKey;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        RateLimitService service = rateLimitService.getIfAvailable();
        RateLimitProperties properties = rateLimitProperties.getIfAvailable();
        if (service == null || properties == null) {
            log.warn("[RateLimitQuota] framework4j-rate-limit 未启用（无 RateLimitService/Properties），blob PUT 的 60 档不生效");
            return;
        }
        // /v1/blobs/* 同时覆盖 GET 下载（拦截器内按方法放行给缺省档）
        registry.addInterceptor(new QuotaInterceptor(service, properties, objectMapper, mdcKey))
                .addPathPatterns("/v1/blobs/*");
    }

    /** §9 严格档拦截器：只做配额裁决，不碰业务。 */
    static class QuotaInterceptor implements HandlerInterceptor {

        private final RateLimitService rateLimitService;
        private final RateLimitProperties properties;
        private final ObjectMapper objectMapper;
        private final String mdcKey;

        QuotaInterceptor(RateLimitService rateLimitService, RateLimitProperties properties,
                         ObjectMapper objectMapper, String mdcKey) {
            this.rateLimitService = rateLimitService;
            this.properties = properties;
            this.objectMapper = objectMapper;
            this.mdcKey = mdcKey;
        }

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
                throws IOException {
            if (!(handler instanceof HandlerMethod)) {
                return true;
            }
            if (!"PUT".equalsIgnoreCase(request.getMethod())
                    || !request.getRequestURI().startsWith(BLOB_BUCKET)) {
                return true;                                   // blob GET 等 → 放行给框架缺省档
            }
            String ip = clientIp(request);
            if (properties.getWhitelistIps() != null && properties.getWhitelistIps().contains(ip)) {
                return true;
            }
            RateLimitService.AcquireResult result = rateLimitService.tryAcquire(
                    properties.getKeyPrefix() + ":ip:" + ip + ":" + BLOB_BUCKET, BLOB_PUT_PER_MINUTE, WINDOW_MS);
            return result.allowed() || writeTooManyRequests(response, result);
        }

        /** XFF 首段 → X-Real-IP → remoteAddr（与框架 RateLimitKeyResolver.resolveIp 同序）。 */
        private String clientIp(HttpServletRequest request) {
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                int comma = xff.indexOf(',');
                String ip = comma > 0 ? xff.substring(0, comma).trim() : xff.trim();
                if (!ip.isEmpty()) {
                    return ip;
                }
            }
            String realIp = request.getHeader("X-Real-IP");
            if (realIp != null && !realIp.isBlank()) {
                return realIp;
            }
            return request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown";
        }

        /** 429 + 信封 10500 + 四个限流响应头（与框架 RateLimitInterceptor.writeTooManyRequests 同款）。 */
        private boolean writeTooManyRequests(HttpServletResponse response,
                                             RateLimitService.AcquireResult result) throws IOException {
            if (properties.isIncludeHeaders()) {
                response.setHeader("X-RateLimit-Limit", String.valueOf(result.limit()));
                response.setHeader("X-RateLimit-Remaining", "0");
                response.setHeader("X-RateLimit-Reset", String.valueOf(result.resetAtMs() / 1000));
                response.setHeader("Retry-After", String.valueOf(result.retryAfterSeconds()));
            }
            String traceId = MDC.get(mdcKey);
            if (traceId != null && !traceId.isBlank()) {
                response.setHeader("X-Trace-Id", traceId);
            }
            response.setStatus(429);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write(objectMapper.writeValueAsString(ApiResponse.fail(ApiCode.TOO_MANY_REQUESTS,
                    "请求过于频繁，请 " + result.retryAfterSeconds() + " 秒后重试")));
            return false;
        }
    }
}
