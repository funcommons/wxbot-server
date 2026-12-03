package com.wechat.sync.server.msg;

import com.fasterxml.jackson.databind.JsonNode;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;

import java.util.ArrayList;
import java.util.List;

/**
 * 一条请求消息的 {@code data}：取标量字段（原查询参数 / 路径参数的落点）与绑定 DTO。
 *
 * <p>取值规则对齐现有接口的参数语义：
 * <ul>
 *   <li>缺失与 {@code null} 等价（查询参数没传）；路径参数在消息里是 {@code data} 的必填字段，
 *       缺失 → 10101，非数字 → 10102（与现有路径解析同文案）；</li>
 *   <li>数值字段接受数值与数值字符串（Jackson 宽松绑定，同现状）；类型不符 → 10102；</li>
 *   <li>字符串字段原样返回、不 trim（现有接口各自判断空串）。</li>
 * </ul>
 * 绑定与校验见 {@link MessageCodec}。
 */
public final class MessageData {

    private static final String MISSING = "PARAM_MISSING";
    private static final String INVALID = "FORMAT_INVALID";

    private static final java.util.Set<String> TRUE_WORDS = java.util.Set.of("true", "on", "yes", "1");
    private static final java.util.Set<String> FALSE_WORDS = java.util.Set.of("false", "off", "no", "0");

    private final JsonNode node;
    private final MessageCodec codec;

    MessageData(JsonNode node, MessageCodec codec) {
        this.node = node == null || node.isNull() || node.isMissingNode() ? null : node;
        this.codec = codec;
    }

    /** 包装一个 {@code data} / {@code filter} 节点（处理器之外的调用方，如拉取流的过滤参数）。 */
    public static MessageData of(JsonNode node, MessageCodec codec) {
        return new MessageData(node, codec);
    }

    /** 原始 {@code data} 节点；缺失为 null。 */
    public JsonNode node() {
        return node;
    }

    /** {@code data} 是否存在。 */
    public boolean isPresent() {
        return node != null;
    }

    /** 字段节点；缺失或 null 返回 null。 */
    public JsonNode get(String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value;
    }

    // ------------------------------------------------------------------ 字符串

    /** 字符串字段：缺失 / null → null；其余按 JSON 文本取值。 */
    public String text(String field) {
        JsonNode value = get(field);
        return value == null ? null : value.asText();
    }

    /** 必填字符串：缺失或空白 → 10101。 */
    public String requiredText(String field) {
        String value = text(field);
        if (value == null || value.isBlank()) {
            throw MessageCodec.error(ApiCode.PARAM_MISSING, MISSING, field, field + " 必填", value);
        }
        return value;
    }

    /** 字符串数组字段（如 {@code task_types[]}）；缺失 → null。元素须为字符串。 */
    public List<String> stringList(String field) {
        JsonNode value = get(field);
        if (value == null) {
            return null;
        }
        if (!value.isArray()) {
            throw MessageCodec.error(ApiCode.PARAM_FORMAT_ERROR, INVALID, field,
                    field + " 必须是数组", value.toString());
        }
        List<String> out = new ArrayList<>(value.size());
        for (JsonNode item : value) {
            if (item.isNull()) {
                throw MessageCodec.error(ApiCode.PARAM_FORMAT_ERROR, INVALID, field,
                        field + " 含空元素", value.toString());
            }
            out.add(item.asText());
        }
        return out;
    }

    /** 数字数组字段（如 {@code subscription_ids[]}）；缺失 → null。 */
    public List<Long> longList(String field) {
        JsonNode value = get(field);
        if (value == null) {
            return null;
        }
        if (!value.isArray()) {
            throw MessageCodec.error(ApiCode.PARAM_FORMAT_ERROR, INVALID, field,
                    field + " 必须是数组", value.toString());
        }
        List<Long> out = new ArrayList<>(value.size());
        for (JsonNode item : value) {
            out.add(parseLong(field, item));
        }
        return out;
    }

    // ------------------------------------------------------------------ 数值

    /** 必填数字（原路径参数）：缺失 → 10101；非数字 → 10102。 */
    public long requiredLong(String field) {
        JsonNode value = get(field);
        if (value == null || (value.isTextual() && value.asText().isBlank())) {
            throw MessageCodec.error(ApiCode.PARAM_MISSING, MISSING, field, field + " 必填", null);
        }
        return parseLong(field, value);
    }

    /** 可选数字：缺失 → null；类型不符 → 10102。 */
    public Long optionalLong(String field) {
        JsonNode value = get(field);
        return value == null ? null : parseLong(field, value);
    }

    /** 可选数字带缺省（原 {@code @RequestParam(defaultValue)}）；类型不符 → 10102。 */
    public long longOr(String field, long fallback) {
        Long value = optionalLong(field);
        return value == null ? fallback : value;
    }

    /** 可选整数：缺失 → null；类型不符 → 10102。 */
    public Integer optionalInt(String field) {
        Long value;
        try {
            value = optionalLong(field);
        } catch (ApiException e) {
            // 原参数类型是 Integer：文案里的「需要类型」跟着它，而不是 long
            throw typeMismatch(field, "Integer");
        }
        if (value == null) {
            return null;
        }
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw typeMismatch(field, "Integer");
        }
        return value.intValue();
    }

    /** 可选整数带缺省（原 {@code @RequestParam(defaultValue)}）。 */
    public int intOr(String field, int fallback) {
        Integer value = optionalInt(field);
        return value == null ? fallback : value;
    }

    /**
     * 可选布尔：缺失 → null；接受 JSON 布尔，以及 Spring {@code StringToBooleanConverter} 认的那几个字符串
     * （true/on/yes/1、false/off/no/0，忽略大小写）——与原查询参数的取值范围一致。
     */
    public Boolean optionalBoolean(String field) {
        JsonNode value = get(field);
        if (value == null) {
            return null;
        }
        if (value.isBoolean()) {
            return value.booleanValue();
        }
        if (value.isTextual()) {
            String text = value.asText().trim();
            if (TRUE_WORDS.contains(text.toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
            if (FALSE_WORDS.contains(text.toLowerCase(java.util.Locale.ROOT))) {
                return false;
            }
        } else if (value.isIntegralNumber()) {
            long number = value.longValue();
            if (number == 1L) {
                return true;
            }
            if (number == 0L) {
                return false;
            }
        }
        throw typeMismatch(field, "Boolean");
    }

    /** 可选布尔带缺省（原 {@code @RequestParam(defaultValue="false") boolean}）。 */
    public boolean booleanOr(String field, boolean fallback) {
        Boolean value = optionalBoolean(field);
        return value == null ? fallback : value;
    }

    private long parseLong(String field, JsonNode value) {
        if (value.isIntegralNumber() && value.canConvertToLong()) {
            return value.longValue();
        }
        if (value.isTextual()) {
            try {
                return Long.parseLong(value.asText().trim());
            } catch (NumberFormatException ignored) {
                // 落到下面的类型不匹配
            }
        }
        throw typeMismatch(field, "long");
    }

    /**
     * 类型不匹配（原 {@code @RequestParam long page} 收到 {@code page=x} 那种）：信封与框架对
     * {@code MethodArgumentTypeMismatchException} 的处理逐字相同——10102 + 一句文案，不带 {@code error[]}。
     */
    private static ApiException typeMismatch(String field, String expected) {
        return new ApiException(ApiCode.PARAM_FORMAT_ERROR,
                "参数 [" + field + "] 类型不匹配，需要类型: " + expected);
    }

    // ------------------------------------------------------------------ 绑定

    /** 等价于 {@code @Valid @RequestBody}（必带）。 */
    public <T> T bind(Class<T> type) {
        return codec.bindRequired(node, type);
    }

    /** 等价于 {@code @Valid @RequestBody(required = false)}。 */
    public <T> T bindOptional(Class<T> type) {
        return codec.bindOptional(node, type);
    }

    /** 等价于不带 {@code @Valid} 的必带请求体。 */
    public <T> T bindUnvalidated(Class<T> type) {
        return codec.bindRequiredUnvalidated(node, type);
    }

    /** 等价于不带 {@code @Valid} 的可空请求体。 */
    public <T> T bindOptionalUnvalidated(Class<T> type) {
        return codec.bindOptionalUnvalidated(node, type);
    }

    /** 转成 JSON 树（交给处理器自行加工后再绑定或调用 Service）。 */
    public com.fasterxml.jackson.databind.node.ObjectNode copyObject() {
        if (node == null) {
            return codec.object();
        }
        if (!node.isObject()) {
            throw MessageCodec.error(ApiCode.PARAM_FORMAT_ERROR, "data 必须是 JSON 对象");
        }
        return node.deepCopy();
    }

    /** 编解码器（处理器需要读写 JSON 时用）。 */
    public MessageCodec codec() {
        return codec;
    }
}
