package com.wechat.sync.server.msg;

import jakarta.servlet.http.HttpServletRequest;

/**
 * HTTP 层的小工具：客户端 IP 解析。
 *
 * <p>次序与框架 {@code RateLimitKeyResolver.resolveIp} / 本服务 {@code RateLimitQuotaConfig} 一致：
 * {@code X-Forwarded-For} 首段 → {@code X-Real-IP} → {@code remoteAddr}。只在可信代理之后部署时
 * 才认转发头（内网部署前提，同 API_DESIGN §3）。
 */
public final class MessageHttp {

    private MessageHttp() {
    }

    /** 客户端 IP（限流维度与匿名主体的幂等隔离域）。 */
    public static String clientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            String ip = (comma > 0 ? xff.substring(0, comma) : xff).trim();
            if (!ip.isEmpty()) {
                return ip;
            }
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown";
    }
}
