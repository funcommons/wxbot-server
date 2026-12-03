package com.wechat.sync.server.common;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.TraceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

/**
 * 请求体 gzip 解压过滤器：消息化接口的推送 {@code POST /v1/push}（MESSAGE_API_DESIGN §6.1 请求头
 * {@code Content-Encoding: gzip}；wxbot-helper 对超过阈值的上报体一律压缩后再发）。
 *
 * <p><b>机制</b>：仅当 {@code Content-Encoding} 含 {@code gzip}（兼容 {@code x-gzip}）时，先把原始体
 * 读进内存（压缩体自身也设上限），用 {@link GZIPInputStream}（JDK 标准库，零新依赖）解压出字节，再以
 * {@link HttpServletRequestWrapper} 把解压结果回放给下游（Jackson 解析）；{@code Content-Encoding}
 * 缺省或为其它值（identity / deflate / br …）时请求<b>原样透传</b>。声明了 gzip 但体不是合法 gzip
 * （含空体）时，把<b>原始字节无损回放</b>给下游，由下游按裸 JSON 路径自行裁决——绝不把
 * {@code ZipException} 从 Filter 抛成无信封 500，也绝不回传被啃掉头部的残体（见 doFilter 内注释）。
 *
 * <p><b>为什么先整读再解压</b>：{@code GZIPInputStream} 构造期就向前读（gzip 头 10 字节起 + Inflater
 * 内部缓冲），直接架在原始流上会让「回退透传」分支丢失头部字节，无声损坏请求体。
 *
 * <p><b>解压上限</b>：解压后超过 {@code wx-sync.msg.max-push-body-bytes}（缺省 64 MiB）直接回批级
 * 10505 信封，不再把解压结果整读进堆——防「小压缩包、大解压体」把内存打满。推送前面没有别的体积闸门
 * （幂等靠信封里的 {@code mid}，不按请求体做缓存），所以解压大小必须在这一层就受限。
 *
 * <p><b>解压分支 Content-Length 置 -1</b>：请求头里的 Content-Length 是<b>压缩后</b>字节数，
 * 不能拿来描述解压流；不置 -1 的话，任何按该值截断读体的下游都会提前 EOF。
 *
 * <p><b>注册口径（见 {@code MessageTransportFiltersConfig}）</b>：只注册到 {@code /v1/push}，且排在
 * 链首（下游拿到的就是解压后的体）。{@code PUT /v1/blobs/{sha256}} <b>绝不进</b>本过滤器：blob 是
 * 原始字节流，服务端按收到的字节算 sha256 校验（API_DESIGN §2.3 10602），解压即损坏，且内容寻址的
 * 地址就是压缩前的 sha256。
 *
 * <p><b>响应侧不处理</b>：契约未约定响应压缩，本服务响应不压缩，无需对应 {@code Accept-Encoding} 逻辑。
 *
 * @since 0.1.0
 */
@Slf4j
public class GzipRequestDecompressFilter implements Filter {

    /** 本过滤器包装标记（request attribute），防止同请求被二次包装（多注册 / 重入）。 */
    private static final String WRAPPED_ATTR = GzipRequestDecompressFilter.class.getName() + ".WRAPPED";

    /** 排在链首：下游（推送接口的限长读取与 Jackson 解析）拿到的必须是解压后的体。 */
    public static final int FILTER_ORDER = Ordered.HIGHEST_PRECEDENCE + 5;

    /** 解压后大小上限（字节），恒为正数。 */
    private final long maxDecompressedBytes;

    /**
     * @param maxDecompressedBytes 解压后的大小上限（推送 = {@code wx-sync.msg.max-push-body-bytes}）；
     *                            解压后超过它直接回批级 10505 信封，不再把解压结果整读进堆
     */
    public GzipRequestDecompressFilter(long maxDecompressedBytes) {
        if (maxDecompressedBytes <= 0) {
            throw new IllegalArgumentException("解压大小上限必须为正数: " + maxDecompressedBytes);
        }
        this.maxDecompressedBytes = maxDecompressedBytes;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest httpRequest)
                || Boolean.TRUE.equals(request.getAttribute(WRAPPED_ATTR))
                || !isGzipEncoded(httpRequest)) {
            chain.doFilter(request, response);
            return;
        }
        // 先把原始体读进内存再尝试解压，绝不能让 GZIPInputStream 直接架在原始流上：
        // 它构造期就向前读（gzip 头 10 字节起，Inflater 内部缓冲最多 512 字节），一旦声明 gzip
        // 而体并不是 gzip，回退分支若仍透传原请求，下游拿到的是被啃掉头部的残体 → 无声的数据丢失。
        final byte[] raw;
        try {
            raw = readRawBody(httpRequest);
        } catch (RawBodyTooLargeException e) {
            // 压缩体自身就超限（声明 gzip 却灌入海量不可压缩字节）：根本不解压，直接拒
            rejectTooLarge(response, "请求体超过大小上限 " + maxDecompressedBytes + " 字节");
            return;
        }
        byte[] decompressed;
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(raw))) {
            int cap = (int) Math.min(maxDecompressedBytes + 1, Integer.MAX_VALUE);
            byte[] candidate = gzip.readNBytes(cap);
            if (candidate.length > maxDecompressedBytes) {
                rejectTooLarge(response, "请求体解压后超过大小上限 " + maxDecompressedBytes + " 字节");
                return;
            }
            decompressed = candidate;
        } catch (IOException e) {
            // 声明 gzip 但体不是合法 gzip（含空体）：原始字节无损放行，下游按裸 JSON 路径自行裁决
            // （合法 JSON 照常处理，非法则既有 10103 信封）——绝不在 Filter 层抛 ZipException 造无信封 500
            log.warn("[gzip] Content-Encoding: gzip 但请求体不是合法 gzip 流（{} 字节），按原始体透传: {}",
                    raw.length, e.getMessage());
            chain.doFilter(new BufferedBodyRequest(httpRequest, raw), response);
            return;
        }
        request.setAttribute(WRAPPED_ATTR, Boolean.TRUE);
        chain.doFilter(new DecompressedBodyRequest(httpRequest, decompressed), response);
    }

    /** 压缩体读入上限的余量：合法 gzip 流的体积至多比原文多出头部与逐块的少量开销，1 MiB 绰绰有余。 */
    private static final long COMPRESSED_SLACK_BYTES = 1L << 20;

    /**
     * 读入压缩体，上限 = 解压上限 + 余量：合法 gzip 流不会比原文大多少，超过它只可能是
     * 「声明 gzip 却灌入不可压缩字节」的滥用——此时无界整读本身就是内存打满的入口。
     */
    private byte[] readRawBody(HttpServletRequest request) throws IOException {
        long cap = maxDecompressedBytes + COMPRESSED_SLACK_BYTES;
        if (request.getContentLengthLong() > cap) {
            throw new RawBodyTooLargeException();
        }
        int limit = (int) Math.min(cap + 1, Integer.MAX_VALUE);
        byte[] bytes = request.getInputStream().readNBytes(limit);
        if (bytes.length > cap) {
            throw new RawBodyTooLargeException();
        }
        return bytes;
    }

    /** 压缩体自身超限（控制流用，不对外传播）。 */
    private static final class RawBodyTooLargeException extends IOException {
        RawBodyTooLargeException() {
            super("raw body too large");
        }
    }

    /**
     * 体积超限：回批级 10505 信封（HTTP 200，与推送接口自身的体积错误同码）。
     * 字段集与 {@code ApiResponse} 失败信封一致（{@code code / message / data / error / trace_id / timestamp}）；
     * 此时请求还没进到业务层，手写 JSON 而不是走 {@code GlobalExceptionHandler}（它只认 Controller 抛出的异常）。
     */
    private void rejectTooLarge(ServletResponse response, String message) throws IOException {
        if (response instanceof HttpServletResponse httpResponse) {
            httpResponse.setStatus(HttpServletResponse.SC_OK);
        }
        String traceId = TraceContext.getTraceId();
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":" + ApiCode.FILE_SIZE_EXCEED.getCode()
                + ",\"message\":" + jsonString(message)
                + ",\"data\":null,\"error\":null,\"trace_id\":" + jsonString(traceId)
                + ",\"timestamp\":" + System.currentTimeMillis() + "}");
    }

    /** 最小 JSON 字符串转义（消息里只有普通文案与数字，这里只防引号 / 反斜杠 / 控制字符）。 */
    private static String jsonString(String text) {
        if (text == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder(text.length() + 2).append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c < 0x20 ? String.format("\\u%04x", (int) c) : c);
            }
        }
        return out.append('"').toString();
    }

    /** 多值 / 多段编码头（如 "gzip, identity"）按逗号拆分逐段比对，大小写不敏感。 */
    static boolean isGzipEncoded(HttpServletRequest request) {
        String encoding = request.getHeader("Content-Encoding");
        if (encoding == null || encoding.isBlank()) {
            return false;
        }
        for (String token : encoding.split(",")) {
            String value = token.trim();
            if ("gzip".equalsIgnoreCase(value) || "x-gzip".equalsIgnoreCase(value)) {
                return true;
            }
        }
        return false;
    }

    /** 解压分支：Content-Length 头是压缩字节数，对下游必须表现为未知（-1），按读尽为准。 */
    private static final class DecompressedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        DecompressedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            return new BytesServletInputStream(body);
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(
                    new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return -1;
        }

        @Override
        public long getContentLengthLong() {
            return -1;
        }
    }

    /** 回退分支：原始字节原样回放（长度即真实字节数，与原请求 Content-Length 语义一致）。 */
    private static final class BufferedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        BufferedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            return new BytesServletInputStream(body);
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(
                    new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }

    /** byte[] → ServletInputStream（阻塞读，读尽置 finished）。 */
    private static final class BytesServletInputStream extends ServletInputStream {

        private final ByteArrayInputStream in;

        BytesServletInputStream(byte[] body) {
            this.in = new ByteArrayInputStream(body);
        }

        @Override
        public int read() {
            return in.read();
        }

        @Override
        public int read(byte[] b, int off, int len) {
            return in.read(b, off, len);
        }

        @Override
        public boolean isFinished() {
            return in.available() == 0;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            throw new UnsupportedOperationException("阻塞式解压读不支持 ReadListener");
        }
    }
}
