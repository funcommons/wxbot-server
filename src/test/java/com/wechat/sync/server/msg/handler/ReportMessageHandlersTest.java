package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.auth.AccountBinding;
import com.wechat.sync.server.blob.BlobStorage;
import com.wechat.sync.server.blob.controller.BlobController;
import com.wechat.sync.server.blob.dto.BlobUploadVO;
import com.wechat.sync.server.heartbeat.dto.HeartbeatRequest;
import com.wechat.sync.server.heartbeat.dto.HeartbeatVO;
import com.wechat.sync.server.heartbeat.service.HeartbeatService;
import com.wechat.sync.server.message.dto.MessagesIngestVO;
import com.wechat.sync.server.message.dto.MessagesReportRequest;
import com.wechat.sync.server.message.service.MessagesIngestService;
import com.wechat.sync.server.msg.MessageHandler;
import com.wechat.sync.server.msg.MessageProperties;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.relation.dto.RelationsIngestVO;
import com.wechat.sync.server.relation.dto.RelationsReportRequest;
import com.wechat.sync.server.relation.service.RelationsIngestService;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiError;
import fun.commons.framework4j.web.ApiException;
import fun.commons.framework4j.web.ApiResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 上报类处理器的编排单测（原 {@code MessageReportControllerTest} / {@code RelationReportControllerTest} /
 * {@code HeartbeatControllerTest} 随旧 REST 端点一起拆除，用例搬到这里）：
 * <ul>
 *   <li>三个上报的次序——先 {@code requireAccount}（缺 account → 10101），再
 *       {@code AccountBinding.requireRegistered}（令牌与载荷账号不一致 → 10300、未注册 → 10601），最后才落库；</li>
 *   <li>消息批上报的三种信封：全成功 0、部分失败 10700（data 与 error 并存）、整批无一条合法 10100；</li>
 *   <li>{@code blob.put} / {@code blob.get} 的入参换形（base64 解码、size 缺省、内联上限）。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class ReportMessageHandlersTest extends HandlerTestSupport {

    private static final String ACCOUNT = "wxid_t4unit_a";
    private static final String SHA = "0000000000000000000000000000000000000000000000000000000000000001";
    private static final String BLOB_SHA = "4b0000000000000000000000000000000000000000000000000000000000004b";

    private static final String REPORT = "{\"account\":\"" + ACCOUNT + "\",\"batch_ref\":\"b1\",\"chats\":[{"
            + "\"chat_username\":\"t4unit_room@chatroom\",\"messages\":[{\"shard\":\"db/MSG0.db\",\"local_id\":10,"
            + "\"server_id\":\"12345\",\"sort_seq\":1760000000000,\"create_time_raw\":1760000000,"
            + "\"type_code\":\"10000\",\"type_name\":\"文本\","
            + "\"sender_source\":\"SHARD_NAME2ID\",\"body\":\"hi\",\"content_sha256\":\"" + SHA + "\",\"is_revoked\":false}]}]}";
    private static final String RELATIONS = "{\"account\":\"" + ACCOUNT + "\",\"contacts\":[],\"groups\":[],"
            + "\"group_members\":[],\"labels\":[],\"label_members\":[],\"conversations\":[]}";
    private static final String HEARTBEAT = "{\"account\":\"" + ACCOUNT + "\",\"hostname\":\"host-a\","
            + "\"client_version\":\"3.9.10\",\"wechat_version\":\"4.0.6\",\"db_size_bytes\":4096,\"logged_in\":true}";

    @Mock private MessagesIngestService messageIngestService;
    @Mock private RelationsIngestService relationIngestService;
    @Mock private HeartbeatService heartbeatService;
    @Mock private AccountBinding accountBinding;
    @Mock private BlobController blobController;
    @Mock private BlobStorage blobStorage;

    @TempDir
    Path tempDir;

    private final MessageProperties properties = new MessageProperties();
    private Map<MessageType, MessageHandler> handlers;

    @BeforeEach
    void setUp() throws Exception {
        handlers = registered(new ReportMessageHandlers(messageIngestService, relationIngestService,
                heartbeatService, accountBinding, blobController, blobStorage, properties));
    }

    // ------------------------------------------------------------ message.report

    @Test
    void messageReportReturnsZeroEnvelopeWhenEveryEntryLanded() throws Exception {
        MessagesReportRequest request = request();
        given(messageIngestService.requireAccount(ACCOUNT)).willReturn(ACCOUNT);
        given(messageIngestService.ingest(request)).willReturn(new MessagesIngestService.IngestOutcome(List.of(), vo(1)));

        Object result = handlers.get(MessageType.MESSAGE_REPORT).handle(client(ACCOUNT), data(REPORT));

        ApiResponse<?> response = cast(result);
        assertThat(response.getCode()).isZero();
        assertThat(response.getError()).isNull();
        assertThat(((MessagesIngestVO) response.getData()).results()).hasSize(1);
        assertThat(((MessagesIngestVO) response.getData()).batchId()).isEqualTo("1000");
        verify(accountBinding).requireRegistered(ACCOUNT);
    }

    @Test
    void messageReportPartialFailureKeepsDataAndErrorsTogetherUnder10700() throws Exception {
        MessagesReportRequest request = request();
        given(messageIngestService.requireAccount(ACCOUNT)).willReturn(ACCOUNT);
        given(messageIngestService.ingest(request)).willReturn(new MessagesIngestService.IngestOutcome(
                List.of(ApiError.of("chats[0].messages[1].content_sha256", "FORMAT_INVALID", "须 64 位十六进制", "xx")),
                vo(1)));

        ApiResponse<?> response = cast(handlers.get(MessageType.MESSAGE_REPORT).handle(client(ACCOUNT), data(REPORT)));

        assertThat(response.getCode()).as("部分失败 → 10700").isEqualTo(10700);
        assertThat(((MessagesIngestVO) response.getData()).results()).hasSize(1);
        assertThat(response.getError()).hasSize(1);
        assertThat(response.getError().get(0).field()).isEqualTo("chats[0].messages[1].content_sha256");
    }

    @Test
    void messageReportWithNoValidEntryThrows10100CarryingTheErrors() throws Exception {
        given(messageIngestService.requireAccount(ACCOUNT)).willReturn(ACCOUNT);
        given(messageIngestService.ingest(any())).willReturn(new MessagesIngestService.IngestOutcome(
                List.of(ApiError.of("chats[0].messages[0].shard", "FORMAT_INVALID", "shard 必填", null)), vo(0)));

        assertThatThrownBy(() -> handlers.get(MessageType.MESSAGE_REPORT).handle(client(ACCOUNT), data(REPORT)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(10100);
                    @SuppressWarnings("unchecked")
                    List<ApiError> errors = (List<ApiError>) e.getErrorDetail();
                    assertThat(errors).as("10100 也带逐条失败的 error[]").hasSize(1);
                    assertThat(errors.get(0).field()).isEqualTo("chats[0].messages[0].shard");
                });
    }

    /** 绑定校验用的是 service 归一化（trim）后的账号，且必须先于落库。 */
    @Test
    void messageReportBindsOnTheTrimmedAccountBeforeIngest() throws Exception {
        String padded = "  " + ACCOUNT + "  ";
        MessagesReportRequest request = new MessagesReportRequest(padded, null, List.of());
        given(messageIngestService.requireAccount(padded)).willReturn(ACCOUNT);
        given(messageIngestService.ingest(request)).willReturn(new MessagesIngestService.IngestOutcome(List.of(), vo(0)));

        assertThatThrownBy(() -> handlers.get(MessageType.MESSAGE_REPORT).handle(client(ACCOUNT), data(
                "{\"account\":\"  " + ACCOUNT + "  \",\"chats\":[]}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10100));

        InOrder order = inOrder(accountBinding, messageIngestService);
        order.verify(accountBinding).requireRegistered(ACCOUNT);
        order.verify(messageIngestService).ingest(request);
    }

    /** 缺 account 是参数缺失（10101），不是越权：必须先于绑定校验，次序不能反。 */
    @Test
    void messageReportWithMissingAccountStopsAt10101BeforeBindingOrIngest() throws Exception {
        given(messageIngestService.requireAccount(null))
                .willThrow(new ApiException(ApiCode.PARAM_MISSING, "account 必填"));

        assertThatThrownBy(() -> handlers.get(MessageType.MESSAGE_REPORT).handle(client(ACCOUNT), data("{\"chats\":[]}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));

        verifyNoInteractions(accountBinding);
        verify(messageIngestService, never()).ingest(any());
    }

    /** 绑定不通过（令牌账号 ≠ 载荷账号 10300 / 未注册 10601）原样上抛，且不落库。 */
    @Test
    void messageReportPropagatesBindingFailureWithoutIngest() throws Exception {
        given(messageIngestService.requireAccount(ACCOUNT)).willReturn(ACCOUNT);
        given(accountBinding.requireRegistered(ACCOUNT)).willThrow(new ApiException(10300, "令牌账号与载荷账号不一致"));

        assertThatThrownBy(() -> handlers.get(MessageType.MESSAGE_REPORT).handle(client(ACCOUNT), data(REPORT)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10300));
        verify(messageIngestService, never()).ingest(any());
    }

    // ------------------------------------------------------------ relation.report

    @Test
    void relationReportValidatesBindingInOrderThenReturnsTheVoItself() throws Exception {
        RelationsReportRequest request = new RelationsReportRequest(ACCOUNT,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        RelationsIngestVO vo = new RelationsIngestVO(ACCOUNT, new RelationsIngestVO.Upserted(1, 0, 2, 0, 0, 0));
        given(relationIngestService.requireAccount(ACCOUNT)).willReturn(ACCOUNT);
        given(relationIngestService.ingest(request)).willReturn(vo);

        Object result = handlers.get(MessageType.RELATION_REPORT).handle(client(ACCOUNT), data(RELATIONS));

        assertThat(result).as("关系上报没有自己的信封语义：VO 即回执 data").isSameAs(vo);
        InOrder order = inOrder(relationIngestService, accountBinding);
        order.verify(relationIngestService).requireAccount(ACCOUNT);
        order.verify(accountBinding).requireRegistered(ACCOUNT);
        order.verify(relationIngestService).ingest(request);
    }

    @Test
    void relationReportWithMissingAccountStopsAt10101BeforeBinding() throws Exception {
        given(relationIngestService.requireAccount(null))
                .willThrow(new ApiException(ApiCode.PARAM_MISSING, "account 必填"));

        assertThatThrownBy(() -> handlers.get(MessageType.RELATION_REPORT).handle(client(ACCOUNT), data("{}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));

        verifyNoInteractions(accountBinding);
        verify(relationIngestService, never()).ingest(any());
    }

    @Test
    void relationReportPropagatesBindingFailureWithoutIngest() throws Exception {
        given(relationIngestService.requireAccount(ACCOUNT)).willReturn(ACCOUNT);
        given(accountBinding.requireRegistered(ACCOUNT))
                .willThrow(new ApiException(10601, "账号未注册: " + ACCOUNT));

        assertThatThrownBy(() -> handlers.get(MessageType.RELATION_REPORT).handle(client(ACCOUNT), data(RELATIONS)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10601));
        verify(relationIngestService, never()).ingest(any());
    }

    // ------------------------------------------------------------ heartbeat.report

    @Test
    void heartbeatChecksBindingBeforeWritingAndReturnsTheVoItself() throws Exception {
        HeartbeatRequest request = new HeartbeatRequest(ACCOUNT, "host-a", "3.9.10", "4.0.6", 4096L, Boolean.TRUE);
        HeartbeatVO vo = new HeartbeatVO(OffsetDateTime.now());
        given(heartbeatService.requireAccount(ACCOUNT)).willReturn(ACCOUNT);
        given(heartbeatService.heartbeat(ACCOUNT, request)).willReturn(vo);

        Object result = handlers.get(MessageType.HEARTBEAT_REPORT).handle(client(ACCOUNT), data(HEARTBEAT));

        assertThat(result).isSameAs(vo);
        InOrder order = inOrder(heartbeatService, accountBinding);
        order.verify(heartbeatService).requireAccount(ACCOUNT);
        order.verify(accountBinding).requireRegistered(ACCOUNT);
        order.verify(heartbeatService).heartbeat(ACCOUNT, request);
    }

    @Test
    void heartbeatWithMissingAccountStopsAt10101BeforeBinding() throws Exception {
        given(heartbeatService.requireAccount(null))
                .willThrow(new ApiException(ApiCode.PARAM_MISSING, "account 必填"));

        assertThatThrownBy(() -> handlers.get(MessageType.HEARTBEAT_REPORT).handle(client(ACCOUNT), data("{\"hostname\":\"h\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));

        verifyNoInteractions(accountBinding);
        verify(heartbeatService, never()).heartbeat(any(), any());
    }

    // ------------------------------------------------------------ blob.put

    private static final String HELLO = Base64.getEncoder().encodeToString("hi".getBytes(java.nio.charset.StandardCharsets.UTF_8));

    @Test
    void blobPutDecodesInlineContentAndDefaultsSizeToTheDecodedLength() throws Exception {
        given(blobController.put(any(), any(), any())).willReturn(new BlobUploadVO(BLOB_SHA, "stored", 2L));

        Object result = handlers.get(MessageType.BLOB_PUT).handle(client(ACCOUNT),
                data("{\"sha256\":\"" + BLOB_SHA + "\",\"content_base64\":\"" + HELLO + "\"}"));

        assertThat(result).isEqualTo(new BlobUploadVO(BLOB_SHA, "stored", 2L));
        ArgumentCaptor<BlobController.BodySource> body = ArgumentCaptor.forClass(BlobController.BodySource.class);
        verify(blobController).put(eq(BLOB_SHA), eq(2L), body.capture());
        assertThat(body.getValue().open().readAllBytes())
                .as("内联字节与 PUT /v1/blobs/{sha256} 的字节通道走同一段代码")
                .isEqualTo("hi".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void blobPutForwardsDeclaredSizeAndAcceptsUrlSafeAlphabetAndWhitespace() throws Exception {
        // "-_-_" 是 FB FF BF 的 URL-safe 写法（标准字母表是 "+/+/"）
        handlers.get(MessageType.BLOB_PUT).handle(client(ACCOUNT), data("{\"sha256\":\"" + BLOB_SHA + "\",\"size\":3,"
                + "\"content_base64\":\" \\t-_-\\r_ \"}"));

        ArgumentCaptor<BlobController.BodySource> body = ArgumentCaptor.forClass(BlobController.BodySource.class);
        verify(blobController).put(eq(BLOB_SHA), eq(3L), body.capture());
        assertThat(body.getValue().open().readAllBytes()).as("URL-safe 字母表按 -/_ 判定；空白忽略")
                .containsExactly(0xFB, 0xFF, 0xBF);
    }

    @Test
    void blobPutRejectsMissingPiecesBeforeTouchingTheBlobStore() throws Exception {
        assertThatThrownBy(() -> handlers.get(MessageType.BLOB_PUT).handle(client(ACCOUNT),
                data("{\"content_base64\":\"" + HELLO + "\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));

        for (String empty : new String[]{"{}", "{\"content_base64\":\"\"}"}) {
            assertThatThrownBy(() -> handlers.get(MessageType.BLOB_PUT).handle(client(ACCOUNT), data(empty)))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
        }
        assertThatThrownBy(() -> handlers.get(MessageType.BLOB_PUT).handle(client(ACCOUNT),
                data("{\"sha256\":\"" + BLOB_SHA + "\",\"content_base64\":\"@@not-base64@@\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
        verifyNoInteractions(blobController);
    }

    // ------------------------------------------------------------ blob.get

    @Test
    void blobGetInlinesSmallFilesAndNormalizesTheSha() throws Exception {
        Path file = Files.write(tempDir.resolve("blob"), new byte[]{1, 2, 3, (byte) 0xFF});
        given(blobStorage.normalizeSha256(BLOB_SHA.toUpperCase())).willReturn(BLOB_SHA);
        given(blobController.locate(BLOB_SHA)).willReturn(new BlobStorage.BlobFile(file, 4L));

        Object result = handlers.get(MessageType.BLOB_GET).handle(admin(),
                data("{\"sha256\":\"" + BLOB_SHA.toUpperCase() + "\"}"));

        assertThat(result).isEqualTo(Map.of("sha256", BLOB_SHA, "size", 4L,
                "content_base64", Base64.getEncoder().encodeToString(new byte[]{1, 2, 3, (byte) 0xFF})));
    }

    @Test
    void blobGetLeavesOutTheBytesWhenBinaryIsAskedOrTheInlineLimitIsExceeded() throws Exception {
        byte[] bytes = new byte[64];
        Path file = Files.write(tempDir.resolve("blob"), bytes);
        given(blobStorage.normalizeSha256(BLOB_SHA)).willReturn(BLOB_SHA);
        given(blobController.locate(BLOB_SHA)).willReturn(new BlobStorage.BlobFile(file, 64L));

        assertThat(handlers.get(MessageType.BLOB_GET).handle(admin(), data("{\"sha256\":\"" + BLOB_SHA
                + "\",\"binary\":true}")))
                .as("binary=true：字节由传输层的二进制帧承载")
                .isEqualTo(Map.of("sha256", BLOB_SHA, "size", 64L));
        assertThat(handlers.get(MessageType.BLOB_GET).handle(admin(), data("{\"sha256\":\"" + BLOB_SHA
                + "\",\"inline_max_bytes\":32}")))
                .as("size 超过调用方给的内联上限：不带字节，调用方走 GET /v1/blobs/{sha256}")
                .isEqualTo(Map.of("sha256", BLOB_SHA, "size", 64L));
        assertThat(handlers.get(MessageType.BLOB_GET).handle(admin(), data("{\"sha256\":\"" + BLOB_SHA
                + "\",\"inline_max_bytes\":64}")))
                .as("恰到上限：照样内联")
                .isEqualTo(Map.of("sha256", BLOB_SHA, "size", 64L, "content_base64",
                        Base64.getEncoder().encodeToString(bytes)));
    }

    /** 超过硬上限的 inline_max_bytes 不报错、按硬上限计：大文件由硬上限挡在堆外。 */
    @Test
    void blobGetClampsInlineLimitToTheConfiguredHardCap() throws Exception {
        byte[] bytes = new byte[16];
        Path file = Files.write(tempDir.resolve("blob"), bytes);
        properties.setMaxInlineBlobHardBytes(8);
        given(blobStorage.normalizeSha256(BLOB_SHA)).willReturn(BLOB_SHA);
        given(blobController.locate(BLOB_SHA)).willReturn(new BlobStorage.BlobFile(file, 16L));

        assertThat(handlers.get(MessageType.BLOB_GET).handle(admin(), data("{\"sha256\":\"" + BLOB_SHA
                + "\",\"inline_max_bytes\":1000000}")))
                .as("调用方要 100 万，硬上限只有 8：16 字节的文件也不内联")
                .isEqualTo(Map.of("sha256", BLOB_SHA, "size", 16L));
    }

    @Test
    void blobGetRejectsMissingOrMalformedShaWithoutLocatingAnything() throws Exception {
        given(blobStorage.normalizeSha256("zz"))
                .willThrow(new ApiException(ApiCode.PARAM_FORMAT_ERROR, "sha256 须为 64 位十六进制"));

        assertThatThrownBy(() -> handlers.get(MessageType.BLOB_GET).handle(admin(), data("{}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
        assertThatThrownBy(() -> handlers.get(MessageType.BLOB_GET).handle(admin(), data("{\"sha256\":\"zz\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
        verifyNoInteractions(blobController);
    }

    @Test
    void blobGetRejectsNegativeOrNonNumericInlineLimit() throws Exception {
        Path file = Files.write(tempDir.resolve("blob"), new byte[16]);
        given(blobStorage.normalizeSha256(BLOB_SHA)).willReturn(BLOB_SHA);
        given(blobController.locate(BLOB_SHA)).willReturn(new BlobStorage.BlobFile(file, 16L));

        for (String inline : new String[]{"-1", "\"big\"", "1.5"}) {
            assertThatThrownBy(() -> handlers.get(MessageType.BLOB_GET).handle(admin(), data(
                    "{\"sha256\":\"" + BLOB_SHA + "\",\"inline_max_bytes\":" + inline + "}")))
                    .as("inline_max_bytes=" + inline)
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
        }
    }

    @Test
    void blobGetTurnsAnUnreadableFileIntoASystemBusyError() throws Exception {
        Path gone = tempDir.resolve("gone");                     // 登记过、盘上却没有的文件
        given(blobStorage.normalizeSha256(BLOB_SHA)).willReturn(BLOB_SHA);
        given(blobController.locate(BLOB_SHA)).willReturn(new BlobStorage.BlobFile(gone, 4L));

        assertThatThrownBy(() -> handlers.get(MessageType.BLOB_GET).handle(admin(), data("{\"sha256\":\"" + BLOB_SHA + "\"}")))
                .isInstanceOfSatisfying(ApiException.class, e ->
                        assertThat(e.getCode()).isEqualTo(ApiCode.SYSTEM_BUSY.getCode()));
    }

    // ------------------------------------------------------------ 夹具

    @SuppressWarnings("unchecked")
    private static <T> ApiResponse<T> cast(Object result) {
        return (ApiResponse<T>) result;
    }

    private MessagesReportRequest request() {
        return new MessagesReportRequest(ACCOUNT, "b1", List.of(new MessagesReportRequest.ChatItem(
                "t4unit_room@chatroom", null, List.of(new MessagesReportRequest.MessageItem("db/MSG0.db", 10L,
                "12345", null, 1760000000000L, 1760000000L, "10000", "文本", null, "SHARD_NAME2ID", "hi", null,
                SHA, Boolean.FALSE, null)))));
    }

    private MessagesIngestVO vo(int resultCount) {
        List<MessagesIngestVO.MessageResult> results = java.util.stream.IntStream.range(0, resultCount).mapToObj(
                i -> new MessagesIngestVO.MessageResult("db/MSG0.db", 10L, "srv:12345", "101", "inserted")).toList();
        return new MessagesIngestVO("1000", results, List.of());
    }
}
