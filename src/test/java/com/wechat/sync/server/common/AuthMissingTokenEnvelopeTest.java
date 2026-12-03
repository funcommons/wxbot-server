package com.wechat.sync.server.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 传输层契约回归（真机冒烟缺陷 #3）：缺 / 无效令牌访问受保护的入口必须返回 <b>HTTP 200 + 10200 族认证信封</b>
 * （{@code data=null}、{@code trace_id} 非空），不得再是 HTTP 500 + 10001「系统繁忙」。
 *
 * <p><b>回归面</b>：旧 REST 同步接口拆除（2026-12-03）后，走框架 {@code TokenInterceptor} 的 REST 入口只剩
 * blob 字节通道（{@code PUT/GET /v1/blobs/{sha256}}）——缺陷当初就出在这条路上
 * （framework4j-web 的 {@code GlobalExceptionHandler} 无 {@code AuthException} 条目 → 落兜底 → HTTP 500 + 10001；
 * 修复是 {@code config.AuthExceptionMapping}）。消息化入口 {@code POST /v1/push} 的批级认证信封一并对齐。
 *
 * <p><b>码的钉死依据</b>：framework4j-accesstoken {@code TokenInterceptor} 对缺 {@code Authorization} 头固定抛
 * {@code AuthException(10200, "未提供认证令牌")}，签名错 / 格式错为 10202 / 10207；消息化网关对匿名批次同样
 * 抛 {@code UNAUTHORIZED}（MessageGateway）。故缺头场景<b>钉死 code == 10200</b>，无效令牌按「同族」断言 102xx 段。
 * 鉴权在业务之前失败，故本类不注册账号、不写任何库行。
 */
@SpringBootTest(properties = "spring.test.context.failure.threshold=2")
@AutoConfigureMockMvc
class AuthMissingTokenEnvelopeTest {

    private static final String BLOB_URI = "/v1/blobs/" + "0".repeat(64);

    /** framework4j ApiCode.SYSTEM_BUSY：缺陷现场的错误形态，修复后必须绝迹。 */
    private static final int SYSTEM_BUSY_CODE = 10001;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    /** 三个受保护入口的「无认证上下文」最小请求（都拦在鉴权层，不触达业务校验 / 落库）。 */
    static Stream<Named> protectedEntrypoints() {
        return Stream.of(
                new Named("PUT blob", put(BLOB_URI).contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(new byte[]{1, 2, 3})),
                new Named("GET blob", get(BLOB_URI)),
                new Named("POST push", post("/v1/push").contentType(MediaType.APPLICATION_JSON)
                        // 一条信封完整的消息：唯一的问题只剩令牌（空批会先被 10101 拒在信封校验）
                        .content("{\"messages\":[{\"v\":1,\"mid\":\"m-auth-envelope\",\"type\":\"status.get\","
                                + "\"ts\":1760000000}]}")));
    }

    record Named(String name, MockHttpServletRequestBuilder request) {
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("protectedEntrypoints")
    void missingAuthorizationHeaderReturnsHttp200With10200Envelope(Named entry) throws Exception {
        MvcResult result = mockMvc.perform(entry.request()).andReturn();

        assertThat(result.getResponse().getStatus())
                .as("认证失败必须 HTTP 200（API_DESIGN §1：业务/认证错误不走 4xx/5xx）").isEqualTo(200);
        JsonNode envelope = envelopeOf(result);
        assertThat(envelope.path("code").asInt(-1))
                .as("缺令牌钉死 10200 UNAUTHORIZED").isEqualTo(10200);
        assertEnvelopeShape(envelope);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("protectedEntrypoints")
    void malformedTokenStaysInHttp200And102xxFamily(Named entry) throws Exception {
        MvcResult result = mockMvc.perform(entry.request().header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt-token"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).as("无效令牌同样必须 HTTP 200").isEqualTo(200);
        int code = envelopeOf(result).path("code").asInt(-1);
        assertThat(code).as("无效令牌须落认证 / 主体段（102xx：签名失败 10202 / 格式错 10207 …；消息化入口"
                + "对解析不出的令牌按主体不符 10300）").isBetween(10200, 10399);
        assertThat(code).as("不得再落 10001 系统繁忙").isNotEqualTo(SYSTEM_BUSY_CODE);
        assertEnvelopeShape(envelopeOf(result));
    }

    /** 六字段信封的失败形态：message 非空、data 为 null、trace_id 非空、timestamp 为毫秒数。 */
    private void assertEnvelopeShape(JsonNode envelope) {
        assertThat(envelope.path("message").asText()).as("失败信封 message 必须非空").isNotBlank();
        JsonNode data = envelope.path("data");
        assertThat(data.isMissingNode() || data.isNull())
                .as("认证失败信封 data 必须为 null（API_DESIGN §2.1）").isTrue();
        assertThat(envelope.path("trace_id").asText())
                .as("trace_id 必须非空（API_DESIGN §1：链路追踪）").isNotBlank();
        assertThat(envelope.path("timestamp").asLong(-1)).as("timestamp 必须为毫秒数").isPositive();
    }

    private JsonNode envelopeOf(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
}
