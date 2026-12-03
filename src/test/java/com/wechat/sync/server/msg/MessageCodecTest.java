package com.wechat.sync.server.msg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fun.commons.framework4j.web.ApiException;
import jakarta.validation.Validation;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.HttpMessageNotReadableException;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 编解码与信封基础件（纯单元测试，不起 Spring）：规范化哈希、JSON 字符串字段还原、
 * {@code data} → DTO 的绑定与校验、服务端消息 ID。
 */
class MessageCodecTest {

    /** 绑定样例：字段名驼峰，线上 snake_case。 */
    record Sample(@NotBlank(message = "name 不能为空") @Size(max = 4) String name, Integer count) {
    }

    /** 嵌套校验样例：容器元素约束。 */
    record Batch(String account, List<@Valid Sample> items) {
    }

    /** 与应用全局同款的线上规则（snake_case + Long→String + 未知字段宽松），其余保持 Jackson 缺省。 */
    private final ObjectMapper mapper = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .registerModule(new com.fasterxml.jackson.databind.module.SimpleModule()
                    .addSerializer(Long.class, com.fasterxml.jackson.databind.ser.std.ToStringSerializer.instance)
                    .addSerializer(Long.TYPE, com.fasterxml.jackson.databind.ser.std.ToStringSerializer.instance))
            .findAndRegisterModules();
    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
    private final MessageCodec codec = new MessageCodec(mapper, validator);

    // ------------------------------------------------------------------ 哈希

    @Test
    void hashIsStableAcrossKeyOrderWhitespaceAndNumberSpelling() throws Exception {
        String a = codec.hash(codec.parse("{\"b\":[1,2,{\"y\":1,\"x\":2}],\"a\":\"文 本 \\\"引号\\\"\",\"c\":1.0}"));
        String b = codec.hash(codec.parse("{ \"c\" : 1 , \"a\" : \"文 本 \\\"引号\\\"\" , \"b\" : [ 1, 2, {\"x\":2,\"y\":1} ] }"));
        String c = codec.hash(codec.parse("{\"a\":null}"));
        String d = codec.hash(codec.parse("{\"a\":\"\"}"));

        assertThat(a).as("键序 / 空白 / 1.0 与 1 不影响哈希").isEqualTo(b);
        assertThat(a).hasSize(64).matches("^[0-9a-f]{64}$");
        assertThat(c).as("null 与空串是不同的载荷").isNotEqualTo(d);
        assertThat(codec.hash(null)).as("缺失 data 与 data:null 同值（都不是 {\"a\":null}）")
                .isEqualTo(codec.hash(codec.parse("null"))).isNotEqualTo(c);
    }

    @Test
    void hashChangesWithAnyPayloadChange() throws Exception {
        String base = codec.hash(codec.parse("{\"task_id\":\"1\",\"outcome\":\"ack\"}"));
        assertThat(codec.hash(codec.parse("{\"task_id\":\"1\",\"outcome\":\"nack\"}"))).isNotEqualTo(base);
        assertThat(codec.hash(codec.parse("{\"task_id\":\"2\",\"outcome\":\"ack\"}"))).isNotEqualTo(base);
        assertThat(codec.hash(codec.parse("{\"task_id\":\"1\",\"outcome\":\"ack\",\"x\":1}")))
                .as("多一个字段即不同").isNotEqualTo(base);
    }

    // ------------------------------------------------------------------ JSON 字符串还原

    @Test
    void expandJsonStringsTurnsPayloadAndResultIntoObjects() throws Exception {
        JsonNode node = codec.parse("""
                {"id":"1","payload":"{\\"chat\\":\\"filehelper\\",\\"text\\":\\"hi\\"}",
                 "result":"[1,2]","error":null,"last_error":"{\\"not\\":\\"touched\\"}",
                 "list":[{"payload":"{}","result":"not json"}]}
                """);
        codec.expandJsonStrings(node, MessageCodec.TASK_JSON_FIELDS);

        assertThat(node.get("payload").isObject()).isTrue();
        assertThat(node.get("payload").get("chat").asText()).isEqualTo("filehelper");
        assertThat(node.get("payload").get("text").asText()).isEqualTo("hi");
        assertThat(node.get("result").isArray()).isTrue();
        assertThat(node.get("last_error").asText()).as("不在还原字段集里的字符串原样保留")
                .isEqualTo("{\"not\":\"touched\"}");
        assertThat(node.get("list").get(0).get("payload").isObject()).as("嵌套层级同样还原").isTrue();
        assertThat(node.get("list").get(0).get("result").asText()).as("非 JSON 字符串原样保留")
                .isEqualTo("not json");
    }

    @Test
    void toJsonUsesTheMapperWireRules() {
        ObjectNode tree = (ObjectNode) codec.toJson(new Wire(123456789012L, "x"));
        assertThat(tree.get("some_id").asText()).as("Long → 字符串、驼峰 → snake_case")
                .isEqualTo("123456789012");
        assertThat(tree.get("name").asText()).isEqualTo("x");
    }

    record Wire(Long someId, String name) {
    }

    // ------------------------------------------------------------------ 绑定与校验

    @Test
    void bindAcceptsSnakeCaseAndLenientNumbers() throws Exception {
        Sample sample = codec.bindRequired(codec.parse("{\"name\":\"abc\",\"count\":\"7\"}"), Sample.class);
        assertThat(sample.name()).isEqualTo("abc");
        assertThat(sample.count()).as("数值字符串按 Jackson 宽松绑定").isEqualTo(7);
        assertThat(codec.bindRequired(codec.parse("{\"name\":\"abc\",\"unknown\":1}"), Sample.class).name())
                .as("未知字段的处理由 ObjectMapper 决定，这里只是不抛").isEqualTo("abc");
    }

    @Test
    void bindRequiredRejectsMissingOrUnconvertibleData() {
        assertThatThrownBy(() -> codec.bindRequired(null, Sample.class))
                .isInstanceOf(HttpMessageNotReadableException.class)
                .hasMessageContaining("data 缺失");
        assertThatThrownBy(() -> codec.bindRequired(codec.parse("[]"), Sample.class))
                .as("data 不是对象而是数组 → 10103 同款异常").isInstanceOf(HttpMessageNotReadableException.class);
        assertThatThrownBy(() -> codec.bindRequired(codec.parse("{\"name\":\"a\",\"count\":\"abc\"}"), Sample.class))
                .isInstanceOf(HttpMessageNotReadableException.class);
        assertThat(codec.bindOptional(null, Sample.class)).as("可空体缺失 → null").isNull();
    }

    @Test
    void validatedRaisesTheSameViolationDetailsAsMvc() throws Exception {
        JsonNode bad = codec.parse("{\"name\":\"\",\"count\":1}");
        assertThatThrownBy(() -> codec.bindRequired(bad, Sample.class))
                .isInstanceOfSatisfying(MessageValidationException.class, e -> {
                    List<org.springframework.validation.FieldError> errors =
                            e.violation().getBindingResult().getFieldErrors();
                    assertThat(errors).hasSize(1);
                    assertThat(errors.get(0).getField()).isEqualTo("name");
                    assertThat(errors.get(0).getDefaultMessage()).isEqualTo("name 不能为空");
                    assertThat(errors.get(0).getCode()).as("约束注解名即错误码（框架据此映射子码）")
                            .isEqualTo("NotBlank");
                });
        assertThat(codec.bindRequired(codec.parse("{\"name\":\"abcd\"}"), Sample.class).name()).isEqualTo("abcd");
        assertThatThrownBy(() -> codec.bindRequired(codec.parse("{\"name\":\"abcde\"}"), Sample.class))
                .as("@Size(max = 4) 越界").isInstanceOf(MessageValidationException.class);
    }

    @Test
    void messageValidationExceptionTranslatesToParamErrorEnvelope() {
        MessageErrors errors = new MessageErrors();
        org.springframework.validation.BeanPropertyBindingResult binding =
                new org.springframework.validation.BeanPropertyBindingResult(new Sample("", null), "data");
        binding.addError(new org.springframework.validation.FieldError("data", "name", "", false,
                new String[]{"NotBlank"}, null, "name 不能为空"));
        org.springframework.core.MethodParameter parameter = new org.springframework.core.MethodParameter(
                getClass().getDeclaredMethods()[0], -1);
        var response = errors.translate(new MessageValidationException(
                new org.springframework.web.bind.MethodArgumentNotValidException(parameter, binding)));
        assertThat(response.getCode()).isEqualTo(10100);
        assertThat(response.getData()).isNull();
        assertThat(response.getError()).hasSize(1);
        assertThat(response.getError().get(0).field()).isEqualTo("name");
        assertThat(response.getError().get(0).message()).isEqualTo("name 不能为空");
    }

    @Test
    void apiExceptionsTranslateWithTheirOwnCodeAndFieldErrors() {
        MessageErrors errors = new MessageErrors();
        var forbidden = errors.translate(new ApiException(fun.commons.framework4j.api.ApiCode.FORBIDDEN, "无权"));
        assertThat(forbidden.getCode()).isEqualTo(10300);
        assertThat(forbidden.getMessage()).isEqualTo("无权");
        var field = errors.translate(MessageCodec.error(fun.commons.framework4j.api.ApiCode.PARAM_MISSING,
                "PARAM_MISSING", "task_id", "task_id 必填", null));
        assertThat(field.getCode()).isEqualTo(10101);
        assertThat(field.getError()).hasSize(1);
        assertThat(field.getError().get(0).field()).isEqualTo("task_id");
        assertThat(field.getError().get(0).code()).isEqualTo("PARAM_MISSING");
    }

    // ------------------------------------------------------------------ 服务端消息 ID

    @Test
    void serverMessageIdsAreWellFormedAndMonotonic() {
        Pattern reply = Pattern.compile("^s-[0-9A-HJKMNP-TV-Z]{26}$");
        Pattern dispatch = Pattern.compile("^d-[0-9A-HJKMNP-TV-Z]{26}$");
        Pattern event = Pattern.compile("^e-[0-9A-HJKMNP-TV-Z]{26}$");
        assertThat(MessageIds.reply()).matches(reply);
        assertThat(MessageIds.dispatch()).matches(dispatch);
        assertThat(MessageIds.event()).matches(event);
        assertThat(MessageIds.reply()).as("28 字符，满足 8–64 的 mid 约束").hasSize(28);

        List<String> sorted = new ArrayList<>();
        List<String> generated = new ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            String id = MessageIds.ulid();
            generated.add(id);
            sorted.add(id);
        }
        sorted.sort(String::compareTo);
        assertThat(generated).as("同毫秒内也单调递增（字典序 = 生成序）").isEqualTo(sorted);
        assertThat(generated).doesNotHaveDuplicates();
    }

    // ------------------------------------------------------------------ 信封线上形态

    @Test
    void envelopeSerializesWithSnakeCaseAndOmitsReplyOnlyFieldsOnRequests() throws Exception {
        String request = mapper.writeValueAsString(MessageEnvelope.request("c-7f3a9c21", "task.cancel",
                "1795586400123", mapper.readTree("{\"task_id\":\"383835432917975040\"}")));
        assertThat(mapper.readTree(request)).isEqualTo(mapper.readTree("""
                {"v":1,"mid":"c-7f3a9c21","type":"task.cancel","ts":"1795586400123",
                 "data":{"task_id":"383835432917975040"}}
                """));

        JsonNode reply = mapper.readTree(mapper.writeValueAsString(MessageEnvelope.reply(
                MessageEnvelope.request("c-7f3a9c21", "task.cancel", "1795586400123", null),
                "s-01JDZ8M0021", "1795586400125", "3e85ef76", 10402, "任务状态冲突", null, null)));
        assertThat(reply.get("reply_to").asText()).as("驼峰 replyTo → reply_to").isEqualTo("c-7f3a9c21");
        assertThat(reply.get("trace_id").asText()).isEqualTo("3e85ef76");
        assertThat(reply.get("code").intValue()).isEqualTo(10402);
        assertThat(reply.has("seq")).as("seq 仅游标型流下发时出现").isFalse();
        assertThat(reply.get("data").isNull()).isTrue();

        JsonNode dispatch = mapper.readTree(mapper.writeValueAsString(MessageEnvelope.dispatch(
                "e-01jdza9f2c31", "message.created", "1795586440899", "c81d60f2", "383840612345678911",
                mapper.readTree("{\"id\":\"1\"}"))));
        assertThat(dispatch.get("seq").asText()).isEqualTo("383840612345678911");
        assertThat(dispatch.has("reply_to")).isFalse();
        assertThat(dispatch.has("code")).isFalse();
    }
}
