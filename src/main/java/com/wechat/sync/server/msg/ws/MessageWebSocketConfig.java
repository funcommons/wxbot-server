package com.wechat.sync.server.msg.ws;

import jakarta.servlet.ServletContext;
import jakarta.websocket.server.ServerContainer;
import com.wechat.sync.server.msg.MessageProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistration;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

import java.util.Arrays;
import java.util.List;

/**
 * WebSocket 绑定接线（MESSAGE_API_DESIGN §5.1 API-MSG-003）：把 {@link MessageWebSocketHandler}
 * 挂到 {@code /v1/ws}，并配置容器侧的帧大小上限。
 *
 * <p><b>Origin 校验</b>（§7.7）：缺省不设置放行名单——Spring 的缺省即「只接受与请求 Host 同源
 * 的 Origin」，管理台由本服务托管，所以同源就是与管理台同源；不带 {@code Origin} 的非浏览器客户端
 * （helper / 脚本）不受影响。TLS 在反向代理终结、或前端由别的域名提供时，用
 * {@code wx-sync.msg.ws.allowed-origins} 追加（逗号分隔，支持 {@code *} 与 {@code http://host:[*]}）。
 *
 * <p><b>令牌不进 URL</b>（ADR-8）：握手不带凭据，鉴权是握手后的首帧 {@code session.open}。
 */
@Slf4j
@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class MessageWebSocketConfig implements WebSocketConfigurer {

    public static final String WS_PATH = "/v1/ws";

    private final MessageWebSocketHandler handler;
    private final MessageProperties properties;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        if (!properties.getWs().isEnabled()) {
            log.info("[Ws] WebSocket 入口已关闭（wx-sync.msg.ws.enabled=false）");
            return;
        }
        WebSocketHandlerRegistration registration = registry.addHandler(handler, WS_PATH);
        List<String> origins = Arrays.stream(properties.getWs().getAllowedOrigins().split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        if (!origins.isEmpty()) {
            registration.setAllowedOriginPatterns(origins.toArray(new String[0]));
        }
        log.info("[Ws] WebSocket 入口 {} 已注册（额外放行 Origin: {}）", WS_PATH,
                origins.isEmpty() ? "无，仅同源" : origins);
    }

    /**
     * 容器参数：单帧上限与信封 {@code max_frame_bytes} 一致（超限帧在容器层即被拒，
     * 连接以 4413 关闭）；发送超时 10 秒，防一个慢客户端长期占住容器线程。
     *
     * <p>同名覆盖 {@code @EnableWebSocket} 缺省登记的那个 bean（本类先于导入的配置类解析，先登记的定义胜出），
     * 以便在 {@link ContainerFactoryBean} 里容忍「没有 Servlet 容器」的场合。
     */
    @Bean
    public ServletServerContainerFactoryBean createWebSocketContainer() {
        ContainerFactoryBean container = new ContainerFactoryBean();
        int maxFrame = properties.getWs().getMaxFrameBytes();
        container.setMaxTextMessageBufferSize(maxFrame);
        container.setMaxBinaryMessageBufferSize(maxFrame);
        container.setAsyncSendTimeout(10_000L);
        return container;
    }

    /**
     * {@link ServletServerContainerFactoryBean} 的容忍版：ServletContext 里没有 WebSocket 容器时静默跳过。
     *
     * <p>标准实现在 {@code afterPropertiesSet} 里找不到 {@code ServerContainer} 属性就抛
     * {@code IllegalStateException}——而 {@code @SpringBootTest} 缺省的 MOCK 环境（MockMvc）里根本没有
     * Servlet 容器，整个应用上下文都起不来，项目里所有既有集成测试会连带失败。真实 Servlet 容器里
     * （属性存在）行为与标准实现逐字相同。
     */
    static final class ContainerFactoryBean extends ServletServerContainerFactoryBean {

        private ServletContext servletContext;

        @Override
        public void setServletContext(ServletContext servletContext) {
            this.servletContext = servletContext;
            super.setServletContext(servletContext);
        }

        @Override
        public void afterPropertiesSet() {
            if (servletContext == null
                    || servletContext.getAttribute(ServerContainer.class.getName()) == null) {
                log.info("[Ws] 当前 ServletContext 不带 WebSocket 容器（Mock 测试环境）：跳过容器参数配置");
                return;
            }
            super.afterPropertiesSet();
        }
    }
}
