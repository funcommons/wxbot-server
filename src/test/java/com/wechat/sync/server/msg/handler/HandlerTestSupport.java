package com.wechat.sync.server.msg.handler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.wechat.sync.server.account.service.TokenService;
import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageData;
import com.wechat.sync.server.msg.MessageHandler;
import com.wechat.sync.server.msg.MessageHandlerRegistry;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageType;
import jakarta.validation.Validation;

import java.util.EnumMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 处理器单测的公共件（纯单元，不起 Spring）：与应用全局同款线上规则的 {@link ObjectMapper} +
 * {@link MessageCodec}（{@code MessageCodecTest} 同款），把一段 snake_case JSON 文本变成处理器拿到的
 * {@link MessageData}；外加按 {@link MessageType} 取出已登记处理器的工具。
 */
abstract class HandlerTestSupport {

    static final ObjectMapper MAPPER = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .registerModule(new SimpleModule()
                    .addSerializer(Long.class, ToStringSerializer.instance)
                    .addSerializer(Long.TYPE, ToStringSerializer.instance))
            .findAndRegisterModules();

    final MessageCodec codec = new MessageCodec(MAPPER, Validation.buildDefaultValidatorFactory().getValidator());

    /** 走一遍 {@code register}，得到「类型 → 处理器」表；同一类型被登记两次即失败（与运行期的注册表同口径）。 */
    static Map<MessageType, MessageHandler> registered(MessageHandlerRegistry.Registrar registrar) {
        Map<MessageType, MessageHandler> handlers = new EnumMap<>(MessageType.class);
        registrar.register((type, handler) -> assertThat(handlers.putIfAbsent(type, handler))
                .as("%s 重复登记", type).isNull());
        return handlers;
    }

    /** {@code data} 的一段 JSON 文本；{@code null} 表示整条消息没带 data。 */
    MessageData data(String json) {
        try {
            return MessageData.of(json == null ? null : MAPPER.readTree(json), codec);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("测试夹具不是合法 JSON", e);
        }
    }

    /** client access 令牌的主体：claims.account 就是任务归属账号。 */
    static MessagePrincipal client(String account) {
        return new MessagePrincipal(MessagePrincipal.Kind.CLIENT, account, TokenService.CLIENT_TYPE,
                Map.of(TokenService.CLAIM_ACCOUNT, account), 0);
    }

    /** admin 令牌的主体（claims 无 account）。 */
    static MessagePrincipal admin() {
        return new MessagePrincipal(MessagePrincipal.Kind.ADMIN, "1", TokenService.ADMIN_TYPE,
                Map.of("uid", "1"), 0);
    }

    /** 订阅消费者主体（poll_token，非 JWT；subject = consumer_id）。 */
    static MessagePrincipal consumer(long consumerId) {
        return new MessagePrincipal(MessagePrincipal.Kind.CONSUMER, String.valueOf(consumerId), null, Map.of(), 0);
    }
}
