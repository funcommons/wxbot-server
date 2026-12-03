package com.wechat.sync.server.msg;

import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 请求类型 → 处理器的登记表（MESSAGE_API_DESIGN §9 服务端骨架的 {@code MessageTypeHandler}）。
 *
 * <p>启动期强校验：{@link MessageType} 目录里的每个类型必须恰好登记一个处理器，
 * 多登记或漏登记都直接拒绝启动——新增类型时不会出现「目录里有、线上 404」的静默缺口。
 */
@Component
public class MessageHandlerRegistry {

    /** 处理器登记器：按领域各写一个 {@code @Configuration}，在 {@link #register} 里逐个配对。 */
    public interface Registrar {
        void register(Binding binding);
    }

    /** 登记入口。 */
    @FunctionalInterface
    public interface Binding {
        void on(MessageType type, MessageHandler handler);
    }

    private final Map<MessageType, MessageHandler> handlers = new EnumMap<>(MessageType.class);

    public MessageHandlerRegistry(List<Registrar> registrars) {
        Binding binding = (type, handler) -> {
            MessageHandler previous = handlers.putIfAbsent(type, handler);
            if (previous != null) {
                throw new IllegalStateException("消息类型 " + type.code() + " 登记了多个处理器");
            }
        };
        for (Registrar registrar : registrars) {
            registrar.register(binding);
        }
        EnumSet<MessageType> missing = EnumSet.allOf(MessageType.class);
        missing.removeAll(handlers.keySet());
        if (!missing.isEmpty()) {
            throw new IllegalStateException("消息类型缺少处理器: " + missing.stream().map(MessageType::code).toList());
        }
    }

    /** 取某类型的处理器（目录内的类型必有）。 */
    public MessageHandler get(MessageType type) {
        MessageHandler handler = handlers.get(type);
        if (handler == null) {
            throw new IllegalStateException("消息类型 " + type.code() + " 没有处理器");
        }
        return handler;
    }

    /** 已登记的类型（测试与诊断用）。 */
    public Set<MessageType> registered() {
        return Set.copyOf(handlers.keySet());
    }
}
