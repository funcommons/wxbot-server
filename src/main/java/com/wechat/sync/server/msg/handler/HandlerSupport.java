package com.wechat.sync.server.msg.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageData;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;

import java.util.Map;

/**
 * 处理器共用的小工具：归一化 1（路径参数并入 {@code data}）与归一化 7（payload 是 JSON 对象）
 * 落到现有 DTO / Controller 时需要的几步换形。
 */
final class HandlerSupport {

    private HandlerSupport() {
    }

    /**
     * 把 {@code data.payload}（线上是 JSON 对象）换成现有 DTO 要的 JSON 字符串。
     * 已经是字符串的原样放行（旧客户端）；既不是对象也不是字符串 → 10102（文案同 TaskService）。
     *
     * @return 可以直接绑定到 {@code TaskCreateRequest} / {@code Schedule*Request} 的节点
     */
    static JsonNode payloadAsString(MessageData data) {
        JsonNode payload = data.get("payload");
        if (payload == null || payload.isTextual()) {
            return data.node();
        }
        if (!payload.isObject()) {
            throw MessageCodec.error(ApiCode.PARAM_FORMAT_ERROR, "FORMAT_INVALID", "payload",
                    "payload 必须是 JSON 对象", payload.toString());
        }
        ObjectNode copy = data.copyObject();
        copy.put("payload", payload.toString());
        return copy;
    }

    /** 去掉若干键后的 {@code data} 副本（如把 {@code subscription_id} 从更新载荷里摘出来再去绑定）。 */
    static JsonNode without(MessageData data, String... fields) {
        if (!data.isPresent()) {
            return null;
        }
        ObjectNode copy = data.copyObject();
        copy.remove(java.util.Arrays.asList(fields));
        return copy;
    }

    /**
     * 把「现有接口回裸标量」的响应包成单键对象（归一化 2）。失败响应原样返回——码 / 文案 / error[]
     * 由网关取用，不能因为包了一层就被当成成功。
     */
    static Object single(String key, fun.commons.framework4j.web.ApiResponse<?> response) {
        return response.isSuccess() ? single(key, response.getData()) : response;
    }

    /** 单键对象；值为 null 时保留键（线上是 {@code {key: null}}）。 */
    static Map<String, Object> single(String key, Object value) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put(key, value);
        return out;
    }

    /** 字段级格式错误（10102，子码 FORMAT_INVALID）。 */
    static ApiException invalid(String field, String message, Object rejected) {
        return MessageCodec.error(ApiCode.PARAM_FORMAT_ERROR, "FORMAT_INVALID", field, message, rejected);
    }
}
