package com.wechat.sync.server.msg;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiError;
import fun.commons.framework4j.web.ApiException;
import jakarta.validation.Validator;
import org.springframework.core.MethodParameter;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.stereotype.Component;
import org.springframework.validation.BindingResult;
import org.springframework.validation.beanvalidation.SpringValidatorAdapter;
import org.springframework.web.bind.MethodArgumentNotValidException;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * 消息编解码：JSON 读写、载荷规范化哈希、{@code data} → 现有 DTO 的绑定与校验。
 *
 * <p>用的是应用全局的 {@link ObjectMapper}（snake_case + Long→String），所以 VO 转成
 * 回执 {@code data} 的结果与现有接口响应的 {@code data} 完全同形；{@code data} 绑定到
 * DTO 走的也是 {@code @RequestBody} 同一套 Jackson 规则（数值与数值字符串互认、未知字段忽略）。
 *
 * <p>绑定失败与校验失败的信封不自己拼：抛出与 MVC 同款的
 * {@link HttpMessageNotReadableException} / {@link MethodArgumentNotValidException}，
 * 交给框架 {@code GlobalExceptionHandler} 的同名方法翻译，保证错误码、{@code error[]} 的
 * 字段路径与子码和现有接口逐字一致。
 */
@Component
public class MessageCodec {

    /** 校验失败时占位用的方法参数（框架只取 BindingResult，不读参数本身）。 */
    private static final MethodParameter DATA_PARAMETER;

    static {
        Method placeholder;
        try {
            placeholder = MessageCodec.class.getDeclaredMethod("bind", JsonNode.class, Class.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
        DATA_PARAMETER = new MethodParameter(placeholder, 0);
    }

    private final ObjectMapper objectMapper;
    private final SpringValidatorAdapter validator;

    public MessageCodec(ObjectMapper objectMapper, Validator validator) {
        this.objectMapper = objectMapper;
        this.validator = new SpringValidatorAdapter(validator);
    }

    /** 解析一段 JSON 文本；解析失败抛 {@link JsonProcessingException}。 */
    public JsonNode parse(String json) throws JsonProcessingException {
        return objectMapper.readTree(json);
    }

    /** 解析服务端自己落盘的 JSON（事件载荷等）；损坏即抛 {@link IllegalStateException}。 */
    public JsonNode parseTree(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("落盘 JSON 解析失败", e);
        }
    }

    /** 序列化为 JSON 文本（WebSocket 帧、幂等回执落盘共用）。 */
    public String write(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("消息序列化失败", e);
        }
    }

    /** 任意对象（VO / Map / JsonNode）转 JSON 树，序列化规则与 HTTP 响应一致。 */
    public JsonNode toJson(Object value) {
        return value instanceof JsonNode node ? node : objectMapper.valueToTree(value);
    }

    public ObjectNode object() {
        return objectMapper.createObjectNode();
    }

    /** 应用全局的 ObjectMapper（需要带类型读回 JSON 时用）。 */
    public ObjectMapper mapper() {
        return objectMapper;
    }

    /** JSON 文本 → 对象（如把落盘的回执读回来）。 */
    public <T> T readValue(String json, Class<T> type) {
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("消息反序列化失败", e);
        }
    }

    // ================================================================== 载荷哈希

    /** 载荷的规范化 SHA-256：对象键排序、数字归一（1 与 1.0 同值）、空白无关。 */
    public String hash(JsonNode data) {
        String canonical = canonical(data == null || data.isNull() ? objectMapper.nullNode() : data);
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256 实现", e);
        }
    }

    /** 规范化 JSON 文本（幂等哈希的输入，不是线上形态）。 */
    String canonical(JsonNode node) {
        StringBuilder sb = new StringBuilder();
        appendCanonical(sb, node);
        return sb.toString();
    }

    private void appendCanonical(StringBuilder sb, JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            sb.append("null");
        } else if (node.isObject()) {
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            names.sort(String::compareTo);
            sb.append('{');
            boolean first = true;
            for (String name : names) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                quote(sb, name);
                sb.append(':');
                appendCanonical(sb, node.get(name));
            }
            sb.append('}');
        } else if (node.isArray()) {
            sb.append('[');
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                appendCanonical(sb, node.get(i));
            }
            sb.append(']');
        } else if (node.isNumber()) {
            sb.append(new BigDecimal(node.asText()).stripTrailingZeros().toPlainString());
        } else if (node.isBoolean()) {
            sb.append(node.booleanValue());
        } else {
            quote(sb, node.asText());
        }
    }

    private void quote(StringBuilder sb, String text) {
        sb.append(objectMapper.createObjectNode().textNode(text).toString());
    }

    // ================================================================== 绑定与校验

    /**
     * {@code data} → DTO（等价于 {@code @RequestBody}）：转换失败 → 10103。
     * {@code data} 缺失或为 null 时返回 null，由调用方决定按必填还是可空处理。
     */
    public <T> T bind(JsonNode data, Class<T> type) {
        if (data == null || data.isNull() || data.isMissingNode()) {
            return null;
        }
        try {
            return objectMapper.treeToValue(data, type);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new HttpMessageNotReadableException("data 无法绑定为 " + type.getSimpleName(), e);
        }
    }

    /**
     * 等价于 {@code @Valid @RequestBody}（必带）：缺失 → 10103；转换失败 → 10103；
     * 约束不满足 → 10100 + {@code error[]}（与现有接口同码同字段）。
     */
    public <T> T bindRequired(JsonNode data, Class<T> type) {
        T dto = bind(data, type);
        if (dto == null) {
            throw new HttpMessageNotReadableException("data 缺失", new IllegalArgumentException("data is null"));
        }
        return validated(dto);
    }

    /** 等价于 {@code @Valid @RequestBody(required = false)}：缺失返回 null，带了才校验。 */
    public <T> T bindOptional(JsonNode data, Class<T> type) {
        T dto = bind(data, type);
        return dto == null ? null : validated(dto);
    }

    /** 等价于不带 {@code @Valid} 的必带请求体。 */
    public <T> T bindRequiredUnvalidated(JsonNode data, Class<T> type) {
        T dto = bind(data, type);
        if (dto == null) {
            throw new HttpMessageNotReadableException("data 缺失", new IllegalArgumentException("data is null"));
        }
        return dto;
    }

    /** 等价于不带 {@code @Valid} 的可空请求体。 */
    public <T> T bindOptionalUnvalidated(JsonNode data, Class<T> type) {
        return bind(data, type);
    }

    /** Bean 校验；失败抛 {@link MessageValidationException}（框架翻译成 10100 信封）。 */
    public <T> T validated(T dto) {
        BindingResult errors = new org.springframework.validation.BeanPropertyBindingResult(dto, "data");
        validator.validate(dto, errors);
        if (errors.hasErrors()) {
            throw new MessageValidationException(new MethodArgumentNotValidException(DATA_PARAMETER, errors));
        }
        return dto;
    }

    // ================================================================== 归一化

    /** 任务域线上为 JSON 对象的字段（归一化 7：库内 JSONB，旧接口是 JSON 字符串）。 */
    public static final Set<String> TASK_JSON_FIELDS = Set.of("payload", "result");

    /**
     * 递归把 {@code fields} 里「内容是 JSON 对象 / 数组的字符串」原地还原成 JSON 节点
     * （MESSAGE_API_DESIGN §4.4 归一化 7）；不是 JSON 的字符串（历史脏数据）原样保留。
     */
    public void expandJsonStrings(JsonNode node, Set<String> fields) {
        if (node == null || node.isValueNode()) {
            return;
        }
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                JsonNode value = object.get(name);
                if (fields.contains(name) && value.isTextual()) {
                    String text = value.asText().trim();
                    if (text.startsWith("{") || text.startsWith("[")) {
                        try {
                            JsonNode parsed = parse(text);
                            if (parsed.isObject() || parsed.isArray()) {
                                object.set(name, parsed);
                                value = parsed;
                            }
                        } catch (JsonProcessingException ignored) {
                            // 历史数据 / 非 JSON 文本：保留字符串形态
                        }
                    }
                }
                expandJsonStrings(value, fields);
            }
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                expandJsonStrings(item, fields);
            }
        }
    }

    // ================================================================== 错误构造

    /** 简单错误（无字段级明细）。 */
    public static ApiException error(ApiCode code, String message) {
        return new ApiException(code, message);
    }

    /** 字段级错误（{@code error[]} 一条）。 */
    public static ApiException error(ApiCode code, String subCode, String field, String message, Object rejected) {
        return new ApiException(code, message, List.of(ApiError.of(field, subCode, message, rejected)));
    }
}
