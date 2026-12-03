package com.wechat.sync.server.common;

import com.wechat.sync.server.config.MessageTransportFiltersConfig;
import com.wechat.sync.server.msg.MessageController;
import com.wechat.sync.server.msg.MessageProperties;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.mock.web.DelegatingServletInputStream;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.AntPathMatcher;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 传输层契约回归（真机冒烟缺陷 #2）——<b>纯单元</b>，不起 Spring 上下文：
 * {@code Content-Encoding: gzip} 的请求体必须在过滤器层解压，下游（{@code POST /v1/push} 的限长读取
 * 与 Jackson 解析）读到的是<b>解压后</b>的原文；无该头 / 非该值的请求原样透传；
 * 且 {@code /v1/blobs/*} 必须在作用域外。
 * 修前全工程无请求体解压处理，gzip 字节被 Jackson 当裸 JSON → 10103。
 *
 * <p>断言分两层：流行为直接驱动 {@link GzipRequestDecompressFilter}；作用域落在注册配置上——该 Filter
 * 无路径感知，{@code /v1/blobs/*} 的豁免由 {@code FilterRegistrationBean} 的 urlPatterns 决定，
 * 配置类的 {@code @Bean} 方法可无 Spring 上下文直接 new 调用。解压上限恒在（构造器强制为正数）：
 * 推送没有按请求体的幂等缓存兜着，解压大小必须在这一层就受限。
 */
class GzipRequestDecompressFilterTest {

    private static final String PUSH_URI = MessageController.PUSH_PATH;
    private static final String BLOB_SHA =
            "4b0000000000000000000000000000000000000000000000000000000000004b";
    private static final String BLOB_URI = "/v1/blobs/" + BLOB_SHA;

    private static final byte[] PLAIN =
            "{\"messages\":[{\"type\":\"status.get\",\"mid\":\"m-gzip\",\"ts\":1760000000}]}"
                    .getBytes(StandardCharsets.UTF_8);

    /** 应用缺省上限（64 MiB）的实例：下面几条流行为用例都远小于上限。 */
    private final GzipRequestDecompressFilter filter =
            new GzipRequestDecompressFilter(new MessageProperties().getMaxPushBodyBytes());

    @Test
    void gzipBodyIsDecompressedForTheDownstreamChain() throws Exception {
        MockHttpServletRequest request = request(PUSH_URI, "gzip", gzip(PLAIN));

        byte[] downstream = throughFilter(request);

        assertThat(downstream)
                .as("Content-Encoding: gzip 的请求体须在过滤器层解压，下游读到的流等于原文")
                .isEqualTo(PLAIN);
        HttpServletRequest wrapped = (HttpServletRequest) chain.getRequest();
        assertThat(wrapped.getContentLengthLong())
                .as("解压后长度不可知：Content-Length 必须置 -1（原值是压缩字节数，按它截断读体会提前 EOF）")
                .isEqualTo(-1L);
    }

    @Test
    void requestWithoutOrWithNonGzipContentEncodingPassesThroughUnwrapped() throws Exception {
        MockHttpServletRequest noHeader = request(PUSH_URI, null, PLAIN);
        assertThat(throughFilter(noHeader)).as("无 Content-Encoding 须原样透传").isEqualTo(PLAIN);
        assertThat(chain.getRequest()).as("不得包装请求").isSameAs(noHeader);

        MockHttpServletRequest otherEncoding = request(PUSH_URI, "identity", PLAIN);
        assertThat(throughFilter(otherEncoding))
                .as("Content-Encoding 非 gzip（identity）不得解压——防 header 存在即解压的误判")
                .isEqualTo(PLAIN);
        assertThat(chain.getRequest()).as("非 gzip 编码不得包装请求").isSameAs(otherEncoding);
    }

    @Test
    void gzipDeclaredButBodyNotGzipFallsBackToRawInsteadOfThrowing500() throws Exception {
        MockHttpServletRequest request = request(PUSH_URI, "gzip", PLAIN);

        assertThat(throughFilter(request))
                .as("声明 gzip 但体不是 gzip：须按原始体放行（下游走既有 10103 信封），"
                        + "不得把 ZipException 从 Filter 抛成无信封 500")
                .isEqualTo(PLAIN);
        HttpServletRequest buffered = (HttpServletRequest) chain.getRequest();
        assertThat(buffered)
                .as("回退分支要判 gzip 必先读流，读过的流无法 isSameAs 原样透传——须包一层 wrapper 回放原始体")
                .isInstanceOf(HttpServletRequestWrapper.class);
        assertThat(buffered.getInputStream().readAllBytes())
                .as("回放字节必须等于原始体（绝不能是被 GZIPInputStream 构造期啃掉头部的残体）")
                .isEqualTo(PLAIN);
        assertThat(buffered.getContentLengthLong())
                .as("回退分支 Content-Length 即原始体真实字节数（与原请求语义一致，不解压分支才置 -1）")
                .isEqualTo(PLAIN.length);
    }

    @Test
    void contentEncodingMatchesCaseInsensitivelyAcrossMultiValueTokens() {
        assertThat(GzipRequestDecompressFilter.isGzipEncoded(request(PUSH_URI, "GZIP", PLAIN)))
                .as("编码值大小写不敏感").isTrue();
        assertThat(GzipRequestDecompressFilter.isGzipEncoded(request(PUSH_URI, "x-gzip", PLAIN)))
                .as("兼容 x-gzip 别名").isTrue();
        assertThat(GzipRequestDecompressFilter.isGzipEncoded(request(PUSH_URI, "gzip, identity", PLAIN)))
                .as("多段编码头按逗号拆分逐段比对").isTrue();
        assertThat(GzipRequestDecompressFilter.isGzipEncoded(request(PUSH_URI, null, PLAIN))).isFalse();
    }

    // ------------------------------------------------------------------ 注册（作用域 / 次序 / 上限取自配置）

    @Test
    void registrationIsPinnedToThePushPathOnlyAndCarriesTheConfiguredLimit() throws Exception {
        MessageProperties messageProperties = new MessageProperties();
        long limit = 4096L;
        messageProperties.setMaxPushBodyBytes(limit);
        var push = new MessageTransportFiltersConfig()
                .pushGzipRequestDecompressFilterRegistration(messageProperties);

        assertThat(push.getUrlPatterns()).as("只挂 /v1/push：不得外溢到 blob 与其它端点")
                .containsExactly(MessageController.PUSH_PATH);
        assertThat(push.getUrlPatterns()).as("禁止裸 @Component 的 /* 缺省（会波及 blob 与查询端点）")
                .doesNotContain("/*", "/v1/blobs/*");
        assertThat(push.getOrder())
                .as("排在链首：下游拿到的必须是解压后的体（order 与实现常量一致）")
                .isEqualTo(GzipRequestDecompressFilter.FILTER_ORDER)
                .isEqualTo(Ordered.HIGHEST_PRECEDENCE + 5);
        assertThat(push.getFilter()).isInstanceOf(GzipRequestDecompressFilter.class);

        // servlet 路径语义：/v1/push 命中，blob 的 PUT/GET 与子路径都不命中
        AntPathMatcher matcher = new AntPathMatcher();
        assertThat(matcher.match(MessageController.PUSH_PATH, PUSH_URI)).isTrue();
        assertThat(matcher.match(MessageController.PUSH_PATH, BLOB_URI))
                .as("/v1/blobs/* 必须在作用域外——blob PUT 是原始字节流，服务端按收到的字节算"
                        + "sha256（10602），解压即损坏；且内容寻址的地址是压缩前的 sha256")
                .isFalse();
        assertThat(matcher.match(MessageController.PUSH_PATH, "/v1/push/more")).isFalse();

        // 上限取自配置：恰到上限放行，多 1 字节即拒（不再有不设上限的实例）
        byte[] fits = new byte[(int) limit];
        MockFilterChain okChain = new MockFilterChain();
        push.getFilter().doFilter(request(PUSH_URI, "gzip", gzip(fits)), new MockHttpServletResponse(), okChain);
        assertThat(((HttpServletRequest) okChain.getRequest()).getInputStream().readAllBytes()).isEqualTo(fits);

        MockHttpServletResponse rejected = new MockHttpServletResponse();
        MockFilterChain untouched = new MockFilterChain();
        push.getFilter().doFilter(request(PUSH_URI, "gzip", gzip(new byte[(int) limit + 1])), rejected, untouched);
        assertThat(untouched.getRequest()).as("解压后超限：不得进入下游链").isNull();
        assertThat(rejected.getContentAsString())
                .contains("\"code\":10505", "请求体解压后超过大小上限 " + limit + " 字节");
    }

    @Test
    void constructorRefusesANonPositiveLimit() {
        assertThatThrownBy(() -> new GzipRequestDecompressFilter(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("解压大小上限必须为正数");
        assertThatThrownBy(() -> new GzipRequestDecompressFilter(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ 解压上限

    private static final long LIMIT = 1024L;

    @Test
    void bodiesWithinTheLimitPassAndOnesThatDecompressBeyondItAreRejected() throws Exception {
        byte[] fits = new byte[(int) LIMIT];            // 恰到上限：放行
        MockHttpServletResponse ok = new MockHttpServletResponse();
        MockFilterChain okChain = new MockFilterChain();
        new GzipRequestDecompressFilter(LIMIT).doFilter(request(PUSH_URI, "gzip", gzip(fits)), ok, okChain);
        assertThat(okChain.getRequest()).as("恰到上限的请求须放行到下游").isNotNull();
        assertThat(((HttpServletRequest) okChain.getRequest()).getInputStream().readAllBytes()).isEqualTo(fits);
        assertThat(ok.getContentAsString()).isEmpty();

        byte[] bomb = new byte[(int) LIMIT + 1];        // 多 1 字节：拒
        MockHttpServletResponse rejected = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        new GzipRequestDecompressFilter(LIMIT).doFilter(request(PUSH_URI, "gzip", gzip(bomb)), rejected, chain);

        assertThat(chain.getRequest()).as("解压后超限：不得进入下游链").isNull();
        assertThat(rejected.getStatus()).as("业务失败一律 HTTP 200").isEqualTo(200);
        assertThat(rejected.getContentAsString())
                .as("批级 10505 信封，字段集同 ApiResponse 失败信封")
                .contains("\"code\":10505", "\"data\":null", "\"error\":null", "\"trace_id\":", "\"timestamp\":")
                .contains("请求体解压后超过大小上限 " + LIMIT + " 字节");
    }

    @Test
    void oversizedRawBodiesAreRejectedWithoutDecompressing() throws Exception {
        long slack = 1L << 20;
        // 声明 gzip 却灌入超过「上限 + 余量」的不可压缩字节：读满即拒，根本不尝试解压
        byte[] flood = new byte[(int) (LIMIT + slack + 1)];
        flood[0] = 31;                                 // 看着像 gzip 魔数，其余全零（非法流）
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        new GzipRequestDecompressFilter(LIMIT).doFilter(request(PUSH_URI, "gzip", flood), response, chain);

        assertThat(chain.getRequest()).as("压缩体自身超限：不得进入下游链").isNull();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString())
                .contains("\"code\":10505", "请求体超过大小上限 " + LIMIT + " 字节");

        // Content-Length 已经声明超限：一个字节都不读
        AtomicInteger reads = new AtomicInteger();
        MockHttpServletRequest declared = new MockHttpServletRequest("POST", PUSH_URI) {
            @Override
            public long getContentLengthLong() {
                return LIMIT + slack + 1;
            }

            @Override
            public ServletInputStream getInputStream() {
                reads.incrementAndGet();
                return new DelegatingServletInputStream(new ByteArrayInputStream(new byte[]{1, 2, 3}));
            }
        };
        declared.addHeader("Content-Encoding", "gzip");
        MockFilterChain untouched = new MockFilterChain();
        new GzipRequestDecompressFilter(LIMIT).doFilter(declared, response, untouched);
        assertThat(untouched.getRequest()).isNull();
        assertThat(reads.get()).as("声明长度超限时不应读体").isZero();
    }

    private MockFilterChain chain;

    /** 走完过滤器链并返回下游读到的字节；{@link #chain} 保留供包装/透传断言。 */
    private byte[] throughFilter(MockHttpServletRequest request) throws Exception {
        chain = new MockFilterChain();
        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).as("过滤器必须放行请求到下游链").isNotNull();
        byte[] seen = ((HttpServletRequest) chain.getRequest()).getInputStream().readAllBytes();
        assertThat(seen).as("下游流内容（uri=%s, Content-Encoding=%s）",
                request.getRequestURI(), request.getHeader("Content-Encoding")).isNotEmpty();
        return seen;
    }

    /**
     * {@link MockHttpServletRequest} 会缓存 {@code getInputStream()}，而真实容器对缓冲后的 body
     * 每次给一条新流；若共用缓存流，透传/回退分支在 {@code GZIPInputStream} 构造期就把流读尽，
     * 下游只能读到空——那是测试造具的假象而非被测行为。故每次调用重开一条指向同一字节的流。
     */
    private static MockHttpServletRequest request(String uri, String contentEncoding, byte[] body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri) {
            @Override
            public ServletInputStream getInputStream() {
                return new DelegatingServletInputStream(new ByteArrayInputStream(body));
            }
        };
        request.setRequestURI(uri);
        request.setContentType("application/json");
        request.setContent(body);
        if (contentEncoding != null) {
            request.addHeader("Content-Encoding", contentEncoding);
        }
        return request;
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(buffer)) {
            gzip.write(raw);
        }
        return buffer.toByteArray();
    }
}
