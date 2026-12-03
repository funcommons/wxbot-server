package com.wechat.sync.server.msg;

import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiResponse;
import fun.commons.framework4j.web.TraceContext;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 运维端点（Spring Boot Actuator）的访问闸（MESSAGE_API_DESIGN §7.6）：只对<b>管理员</b>开放。
 *
 * <p>项目没有引入 Spring Security，鉴权一直是「框架拦截器 + {@code @RequiresToken}」，而 Actuator 端点不是
 * 业务 Controller，拦不到——所以这里在 Servlet 过滤器层把关：{@code /actuator/**} 的每个请求都要带管理员令牌
 * （admin JWT 或管理台固定串，与 {@code /v1/push} 同一套 {@link MessageAuthenticator}），否则 401 / 403。
 * 未带令牌 401 + 10200，令牌无效 401 + 原码，主体不是管理员 403 + 10300。
 *
 * <p>暴露哪些端点由 {@code management.endpoints.web.exposure.include} 决定（application.yml：只有
 * {@code health} 与 {@code metrics}）；这里的闸不管暴露哪些，一律要求管理员令牌。
 */
@Configuration
@RequiredArgsConstructor
public class MessageOpsGuard {

    /** 管理台固定串之外没有别的免鉴权入口：路径前缀取自 Actuator 配置，改了 base-path 这里跟着改。 */
    @Bean
    public FilterRegistrationBean<Filter> opsEndpointsAdminGuard(MessageAuthenticator authenticator, MessageCodec codec,
                                                                 @Value("${management.endpoints.web.base-path:/actuator}")
                                                                 String basePath) {
        FilterRegistrationBean<Filter> reg = new FilterRegistrationBean<>();
        String pattern = (basePath.endsWith("/") ? basePath : basePath + "/") + "*";
        reg.setFilter((request, response, chain) -> {
            HttpServletRequest req = (HttpServletRequest) request;
            HttpServletResponse resp = (HttpServletResponse) response;
            int code = 0;
            String message = null;
            try {
                MessagePrincipal principal =
                        authenticator.fromAuthorizationHeader(req.getHeader(HttpHeaders.AUTHORIZATION));
                if (MessageAuthenticator.isAnonymous(principal)) {
                    code = ApiCode.UNAUTHORIZED.getCode();
                    message = ApiCode.UNAUTHORIZED.getMessage();
                } else if (!principal.is(MessagePrincipal.Kind.ADMIN)) {
                    code = ApiCode.FORBIDDEN.getCode();
                    message = "运维端点只对管理员开放";
                }
            } catch (MessageAuthException e) {
                code = e.getCode();
                message = e.getMessage();
            }
            if (code == 0) {
                chain.doFilter(request, response);
                return;
            }
            reject(resp, codec, code, message);
        });
        reg.addUrlPatterns(pattern);
        reg.setOrder(Integer.MIN_VALUE + 200);    // 尽早执行（在所有业务过滤器之前）
        reg.setName("opsEndpointsAdminGuard");
        return reg;
    }

    /** 路由层拒绝：HTTP 401 / 403 + 与业务接口同形的 6 字段信封。 */
    private static void reject(HttpServletResponse resp, MessageCodec codec, int code, String message)
            throws IOException {
        boolean forbidden = code == ApiCode.FORBIDDEN.getCode();
        String traceId = TraceContext.getTraceId();
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString();
        }
        resp.setStatus(forbidden ? HttpServletResponse.SC_FORBIDDEN : HttpServletResponse.SC_UNAUTHORIZED);
        resp.setContentType(MediaType.APPLICATION_JSON_VALUE);
        resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
        resp.setHeader("X-Trace-Id", traceId);
        resp.getWriter().write(codec.write(ApiResponse.fail(code, message).withTraceId(traceId)));
    }
}
