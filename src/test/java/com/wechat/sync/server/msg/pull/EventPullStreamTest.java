package com.wechat.sync.server.msg.pull;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageEnvelope;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageData;
import com.wechat.sync.server.msg.MessageStream;
import com.wechat.sync.server.msg.event.entity.WxEventLogEntity;
import com.wechat.sync.server.msg.event.mapper.WxEventLogMapper;
import fun.commons.framework4j.web.ApiException;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code event} 流的游标语义（纯单元测试，Mapper 是替身）：从末尾起步、按 id 升序不漏不重、
 * 批满 / 批空的游标落点、类型过滤、游标形态与保留期过期。
 */
class EventPullStreamTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final MessageCodec codec = new MessageCodec(mapper, Validation.buildDefaultValidatorFactory().getValidator());
    private final WxEventLogMapper eventLogMapper = mock(WxEventLogMapper.class);
    private final EventPullStream stream = new EventPullStream(eventLogMapper, codec);
    private final MessagePrincipal admin = new MessagePrincipal(MessagePrincipal.Kind.ADMIN, "ops", "admin",
            Map.of("uid", "ops"), 0);

    private static String cursor(long seq) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(String.valueOf(seq).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static WxEventLogEntity row(long id, String type) {
        WxEventLogEntity row = new WxEventLogEntity();
        row.setId(id);
        row.setEventType(type);
        row.setData("{\"task_id\":\"" + id + "\"}");
        row.setCreatedAt(OffsetDateTime.parse("2026-11-25T14:00:40+08:00"));
        return row;
    }

    private PullRequest request(Integer limit, String cursor, String typesJson) throws Exception {
        return new PullRequest(MessageStream.EVENT, limit == null ? 100 : limit, 0, cursor,
                MessageData.of(typesJson == null ? null : mapper.readTree(typesJson), codec));
    }

    @Test
    void cursorIsOpaqueBase64UrlOfTheSequenceAndRoundTrips() {
        assertThat(cursor(383840612345678911L)).isEqualTo("MzgzODQwNjEyMzQ1Njc4OTEx").as("与设计文档示例一致");
        assertThat(EventPullStream.decode("MzgzODQwNjEyMzQ1Njc4OTEx")).isEqualTo(383840612345678911L);
        assertThatThrownBy(() -> EventPullStream.decode("not a cursor"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
        assertThatThrownBy(() -> EventPullStream.decode(cursor(-1).replace("-", "")))
                .as("负数 / 非十进制内容不接受").isInstanceOf(ApiException.class);
    }

    @Test
    void firstPullStartsAtTheTailAndNeverReplaysHistory() throws Exception {
        when(eventLogMapper.selectMaxId()).thenReturn(50L);
        when(eventLogMapper.selectAfter(anyLong(), anyInt())).thenReturn(List.of());

        PullBatch batch = stream.fetch(admin, request(100, null, null));

        assertThat(batch.isEmpty()).isTrue();
        assertThat(batch.nextCursor()).as("首次无事件：客户端下一条仍可不带游标").isNull();
        assertThat(eventLogMapper.selectAfter(50, 101)).as("从末尾之后读").isEmpty();
        assertThat(stream.tailCursor()).isEqualTo(cursor(50));
    }

    @Test
    void readsStrictlyAfterTheCursorInIdOrderAndStopsAtLimit() throws Exception {
        when(eventLogMapper.selectMinId()).thenReturn(1L);
        when(eventLogMapper.selectAfter(10L, 6)).thenReturn(List.of(
                row(11, "message.created"), row(12, "task.changed"), row(13, "delivery.changed"),
                row(14, "message.created"), row(15, "task.changed"), row(16, "delivery.changed")));

        PullBatch batch = stream.fetch(admin, request(5, cursor(10), null));

        assertThat(batch.messages()).extracting(m -> m.seq())
                .as("按 id 升序，恰好 limit 条").containsExactly("11", "12", "13", "14", "15");
        assertThat(batch.hasMore()).isTrue();
        assertThat(batch.nextCursor()).as("批满：游标落在最后一条已交付上").isEqualTo(cursor(15));
    }

    @Test
    void exhaustedBatchAdvancesTheCursorToTheLastScannedRow() throws Exception {
        when(eventLogMapper.selectMinId()).thenReturn(1L);
        when(eventLogMapper.selectAfter(10L, 6)).thenReturn(List.of(row(11, "message.created"), row(12, "task.changed")));

        PullBatch batch = stream.fetch(admin, request(5, cursor(10), null));

        assertThat(batch.messages()).hasSize(2);
        assertThat(batch.hasMore()).isFalse();
        assertThat(batch.nextCursor()).isEqualTo(cursor(12));
    }

    @Test
    void typeFilterSkipsNonMatchingEventsWhichStillCountAsConsumed() throws Exception {
        when(eventLogMapper.selectMinId()).thenReturn(1L);
        when(eventLogMapper.selectAfter(10L, 6)).thenReturn(List.of(
                row(11, "message.created"), row(12, "task.changed"), row(13, "delivery.changed"),
                row(14, "task.changed"), row(15, "delivery.changed"), row(16, "task.changed")));
        when(eventLogMapper.selectAfter(16L, 5)).thenReturn(List.of(
                row(17, "task.changed"), row(18, "delivery.changed"), row(19, "task.changed"),
                row(20, "delivery.changed"), row(21, "message.created")));

        PullBatch batch = stream.fetch(admin, request(5, cursor(10), "{\"types\":[\"message.created\"]}"));

        assertThat(batch.messages()).extracting(m -> m.seq()).containsExactly("11", "21");
        assertThat(batch.nextCursor()).as("批被读空：游标推进到最后扫描到的行（被滤掉的同样算已消费）").isEqualTo(cursor(21));
        assertThat(batch.hasMore()).isFalse();

        // 批满时游标只推进到最后一条「已交付」的事件：多取的那一条留给下一次
        when(eventLogMapper.selectAfter(22L, 4)).thenReturn(List.of(
                row(23, "message.created"), row(24, "message.created"), row(25, "message.created"), row(26, "message.created")));
        PullBatch full = stream.fetch(admin, request(3, cursor(22), "{\"types\":[\"message.created\"]}"));
        assertThat(full.messages()).extracting(m -> m.seq()).containsExactly("23", "24", "25");
        assertThat(full.hasMore()).isTrue();
        assertThat(full.nextCursor()).isEqualTo(cursor(25));
    }

    @Test
    void envelopeCarriesSeqTypeMidAndParsedPayload() throws Exception {
        when(eventLogMapper.selectMinId()).thenReturn(1L);
        when(eventLogMapper.selectAfter(0L, 101)).thenReturn(List.of(row(7, "message.created")));

        MessageEnvelope event = stream.fetch(admin, request(100, cursor(0), null)).messages().get(0);

        assertThat(event.seq()).isEqualTo("7");
        assertThat(event.type()).isEqualTo("message.created");
        assertThat(event.mid()).matches(Pattern.compile("^e-[0-9A-HJKMNP-TV-Z]{26}$"));
        assertThat(event.ts()).isEqualTo("1795586440000");
        assertThat(((com.fasterxml.jackson.databind.JsonNode) event.data()).get("task_id").asText()).isEqualTo("7");
        assertThat(event.isReply()).isFalse();
        assertThat(event.code()).isNull();
    }

    @Test
    void cursorOlderThanTheRetentionWindowIsRejected() throws Exception {
        when(eventLogMapper.selectMinId()).thenReturn(20L);

        assertThatThrownBy(() -> stream.fetch(admin, request(100, cursor(10), null)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(10402);
                    assertThat(e.getMessage()).contains("cursor");
                });
        assertThatThrownBy(() -> stream.fetch(admin, request(100, cursor(18), null)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10402));
    }

    @Test
    void cursorJustBeforeTheOldestRetainedRowIsStillValid() throws Exception {
        when(eventLogMapper.selectMinId()).thenReturn(20L);
        when(eventLogMapper.selectAfter(19L, 101)).thenReturn(new ArrayList<>(List.of(row(20, "task.changed"))));

        PullBatch batch = stream.fetch(admin, request(100, cursor(19), null));

        assertThat(batch.messages()).hasSize(1);
        assertThat(batch.nextCursor()).isEqualTo(cursor(20));
    }

    @Test
    void everyReadUsesKeysetPaginationOnId() throws Exception {
        when(eventLogMapper.selectMinId()).thenReturn(1L);
        when(eventLogMapper.selectAfter(anyLong(), anyInt())).thenReturn(List.of());
        stream.fetch(admin, request(100, cursor(99), null));
        ArgumentCaptor<Long> after = ArgumentCaptor.forClass(Long.class);
        org.mockito.Mockito.verify(eventLogMapper).selectAfter(after.capture(), anyInt());
        assertThat(after.getValue()).isEqualTo(99L);
    }
}
