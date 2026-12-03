package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.auth.AccountBinding;
import com.wechat.sync.server.blob.BlobStorage;
import com.wechat.sync.server.blob.controller.BlobController;
import com.wechat.sync.server.blob.dto.BlobUploadVO;
import com.wechat.sync.server.heartbeat.dto.HeartbeatRequest;
import com.wechat.sync.server.heartbeat.service.HeartbeatService;
import com.wechat.sync.server.message.dto.MessagesReportRequest;
import com.wechat.sync.server.message.service.MessagesIngestService;
import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageData;
import com.wechat.sync.server.msg.MessageHandlerRegistry;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageProperties;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.relation.dto.RelationsReportRequest;
import com.wechat.sync.server.relation.service.RelationsIngestService;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import fun.commons.framework4j.web.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 上报类消息：{@code message.report} / {@code relation.report} / {@code heartbeat.report} /
 * {@code blob.put} / {@code blob.get}（MESSAGE_API_DESIGN §5.2 #3–#6、§5.3 #48）。
 *
 * <p>三个上报的编排次序（API_DESIGN §4 的绑定硬规则，{@link AccountBinding}）：
 * 先 {@code service.requireAccount}（缺 account 是参数缺失 → 10101），再
 * {@link AccountBinding#requireRegistered}（载荷 account 与令牌不一致 → 10300、未注册 → 10601），
 * 最后才落库；缺 account 的 10101 必须先于绑定校验，次序不能反。
 *
 * <p>消息批上报保留它自己的信封语义（API_DESIGN §4.2 结果码）：results 全量且无失败 → 0；
 * 部分失败 → {@link ApiResponse#partialSuccess}（code=10700，data.results 只含成功条目 + error[] 列
 * 失败字段，框架原生支持 data 与 error 并存）；整批无一条合法 → 10100（data=null）。
 * wxbot-helper 把 10700 当成功，所以「部分失败」只有服务端自己看得见——运维看
 * {@code wxsync.msg.push} 指标的 {@code code} 标签。
 *
 * <p>blob 的两个类型走 {@link BlobController} 的字节无关入口（§6.4）：内联 {@code content_base64}
 * 只是字节来源之一，查重、校验、落盘与 {@code PUT /v1/blobs/{sha256}} 完全同一段代码。
 */
@Component
@RequiredArgsConstructor
public class ReportMessageHandlers implements MessageHandlerRegistry.Registrar {

    private final MessagesIngestService messageIngestService;
    private final RelationsIngestService relationIngestService;
    private final HeartbeatService heartbeatService;
    private final AccountBinding accountBinding;
    private final BlobController blobController;
    private final BlobStorage blobStorage;
    private final MessageProperties properties;

    @Override
    public void register(MessageHandlerRegistry.Binding binding) {
        binding.on(MessageType.MESSAGE_REPORT, (principal, data) -> {
            MessagesReportRequest request = data.bind(MessagesReportRequest.class);
            accountBinding.requireRegistered(messageIngestService.requireAccount(request.account()));
            MessagesIngestService.IngestOutcome outcome = messageIngestService.ingest(request);
            if (outcome.data().results().isEmpty()) {
                // 10100 也带 error[]：逐条失败 field 已在校验/落库阶段收集（API_DESIGN §2.1）
                throw new ApiException(ApiCode.PARAM_ERROR, "整批无一条合法消息（全部条目校验/落库失败）",
                        outcome.errors());
            }
            return outcome.errors().isEmpty()
                    ? ApiResponse.success(outcome.data())
                    : ApiResponse.partialSuccess(outcome.data(), outcome.errors());
        });
        binding.on(MessageType.RELATION_REPORT, (principal, data) -> {
            RelationsReportRequest request = data.bind(RelationsReportRequest.class);
            accountBinding.requireRegistered(relationIngestService.requireAccount(request.account()));
            return relationIngestService.ingest(request);
        });
        binding.on(MessageType.HEARTBEAT_REPORT, (principal, data) -> {
            HeartbeatRequest request = data.bind(HeartbeatRequest.class);
            String account = heartbeatService.requireAccount(request.account());
            accountBinding.requireRegistered(account);
            return heartbeatService.heartbeat(account, request);
        });
        binding.on(MessageType.BLOB_PUT, this::putBlob);
        binding.on(MessageType.BLOB_GET, this::getBlob);
    }

    /** {@code blob.put}：{@code {sha256, size, content_base64}}（字节也可走 WebSocket 二进制帧，由传输层折成内联）。 */
    private Object putBlob(MessagePrincipal principal, MessageData data) {
        String sha256 = data.requiredText("sha256");
        Long declaredSize = data.optionalLong("size");
        String contentBase64 = data.text("content_base64");
        if (contentBase64 == null || contentBase64.isEmpty()) {
            throw MessageCodec.error(ApiCode.PARAM_MISSING, "PARAM_MISSING", "content_base64",
                    "content_base64 必填（大文件请走 PUT /v1/blobs/{sha256} 的字节通道）", null);
        }
        byte[] bytes;
        try {
            // 兼容标准与 URL-safe 两种字母表（按是否出现 -/_ 判定），忽略空白；Java 的解码器不强制填充
            String compact = contentBase64.replaceAll("\\s", "");
            bytes = compact.indexOf('-') >= 0 || compact.indexOf('_') >= 0
                    ? Base64.getUrlDecoder().decode(compact) : Base64.getDecoder().decode(compact);
        } catch (IllegalArgumentException e) {
            throw HandlerSupport.invalid("content_base64", "content_base64 不是合法的 base64", null);
        }
        Long effectiveSize = declaredSize == null ? (long) bytes.length : declaredSize;
        BlobUploadVO vo = blobController.put(sha256, effectiveSize, () -> new ByteArrayInputStream(bytes));
        return vo;
    }

    /**
     * {@code blob.get}：{@code {sha256, inline_max_bytes?, binary?}} → {@code {sha256, size, content_base64?}}。
     * {@code size ≤ inline_max_bytes}（缺省 1 MiB，可配，硬上限防把大文件读进堆）时内联字节；
     * 否则不带字节，调用方走 {@code GET /v1/blobs/{sha256}}（WebSocket 上 {@code binary=true} 时
     * 回执之后紧随二进制帧，由传输层发送）。
     */
    private Object getBlob(MessagePrincipal principal, MessageData data) {
        String sha = blobStorage.normalizeSha256(data.requiredText("sha256"));
        boolean binary = data.booleanOr("binary", false);
        BlobStorage.BlobFile file = blobController.locate(sha);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sha256", sha);
        out.put("size", file.size());
        long maxInline = data.longOr("inline_max_bytes", properties.getMaxInlineBlobBytes());
        if (maxInline < 0) {
            throw HandlerSupport.invalid("inline_max_bytes", "inline_max_bytes 须为非负整数", maxInline);
        }
        // 超过硬上限按硬上限计（不报错）：小文件照样内联，大文件由硬上限挡在堆外
        maxInline = Math.min(maxInline, properties.getMaxInlineBlobHardBytes());
        if (!binary && file.size() <= maxInline) {
            try {
                out.put("content_base64", Base64.getEncoder().encodeToString(Files.readAllBytes(file.path())));
            } catch (IOException e) {
                throw new fun.commons.framework4j.web.ApiException(ApiCode.SYSTEM_BUSY,
                        "blob 文件读取失败: " + sha + " (" + e.getMessage() + ")");
            }
        }
        return out;
    }
}
