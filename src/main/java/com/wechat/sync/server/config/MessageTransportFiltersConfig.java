package com.wechat.sync.server.config;

import com.wechat.sync.server.common.GzipRequestDecompressFilter;
import com.wechat.sync.server.msg.MessageController;
import com.wechat.sync.server.msg.MessageProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 消息化接口的传输层过滤器接线：目前只有推送的 gzip 请求体解压。
 *
 * <p>{@code POST /v1/push} 带 {@code Content-Encoding: gzip} 的请求体（MESSAGE_API_DESIGN §6.1）在此解压，
 * 带解压上限（{@code wx-sync.msg.max-push-body-bytes}）——推送没有按请求体的幂等缓存兜着，解压大小
 * 在这里就直接受限。
 *
 * <p><b>不用裸 {@code @Component} 注册</b>：Spring Boot 对裸 Filter Bean 的缺省 URL pattern 是
 * {@code /*}，会波及 blob 与管理台的字节端点——必须走 {@link FilterRegistrationBean} 显式限路。
 * {@code PUT /v1/blobs/{sha256}} 是原始字节流（服务端按收到的字节算 sha256），解压即损坏。
 */
@Configuration
public class MessageTransportFiltersConfig {

    /** 推送 {@code POST /v1/push} 的 gzip 解压，带解压上限。 */
    @Bean
    public FilterRegistrationBean<GzipRequestDecompressFilter> pushGzipRequestDecompressFilterRegistration(
            MessageProperties messageProperties) {
        FilterRegistrationBean<GzipRequestDecompressFilter> registration =
                new FilterRegistrationBean<>(new GzipRequestDecompressFilter(messageProperties.getMaxPushBodyBytes()));
        registration.addUrlPatterns(MessageController.PUSH_PATH);
        registration.setOrder(GzipRequestDecompressFilter.FILTER_ORDER);
        registration.setName("pushGzipRequestDecompressFilter");
        return registration;
    }
}
