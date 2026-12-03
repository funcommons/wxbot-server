package com.wechat.sync.server.msg.pull;

import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageEnvelope;
import com.wechat.sync.server.msg.MessageIds;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageStream;
import com.wechat.sync.server.msg.event.entity.WxEventLogEntity;
import com.wechat.sync.server.msg.event.mapper.WxEventLogMapper;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * {@code event} 流：admin 的只读通知流（游标型，无需确认）。
 *
 * <p>游标是不透明串（内部是 base64url 的十进制事件序号）：
 * <ul>
 *   <li>不带游标 → 从当前末尾开始，只看之后发生的事件（不回放历史）；</li>
 *   <li>带游标 → 严格从该序号之后读，按 id 升序；id 序 = 提交序（见 {@link WxEventLogMapper}），不漏不重；</li>
 *   <li>游标早于保留期 → 10402：期间的事件已被清理，客户端不带游标重新拉取并自行对账。</li>
 * </ul>
 * {@code types[]} 过滤在应用层做。游标是「这个消费者在整条流上的进度」：<b>被过滤掉的事件同样算已消费</b>
 * （否则只关心少数类型的常驻消费者会被源源不断的其它类型事件卡住，每次拉取都要重扫越积越多的事件）。
 * 没凑满一批时，游标推进到最后一条<b>扫描过</b>的事件；凑满一批时推进到最后一条<b>交付</b>的事件
 * （多取的那一条留给下一批）。因此换了过滤条件想补看之前被滤掉的事件，要用换之前的游标重拉。
 */
@Component
@RequiredArgsConstructor
public class EventPullStream implements PullStream {

    /** 游标的线上形态：base64url（无填充）的十进制序号。 */
    private static final Pattern SEQ = Pattern.compile("^[0-9]{1,19}$");

    private final WxEventLogMapper eventLogMapper;
    private final MessageCodec codec;

    @Override
    public MessageStream stream() {
        return MessageStream.EVENT;
    }

    @Override
    public PullBatch fetch(MessagePrincipal principal, PullRequest request) {
        boolean fromTail = request.cursor() == null;
        long after = fromTail ? eventLogMapper.selectMaxId() : decode(request.cursor());
        if (!fromTail && expired(after)) {
            throw new ApiException(ApiCode.STATE_CONFLICT,
                    "cursor 已超出事件保留期，请不带 cursor 重新拉取并对账: " + request.cursor());
        }
        List<String> types = request.eventTypes();
        List<MessageEnvelope> out = new ArrayList<>();
        long scanned = after;          // 已扫描到的序号（批被取空时它就是下一批的起点）
        long delivered = after;        // 已交付的最后一条序号（批满时它才是下一批的起点）
        boolean full = false;
        while (out.size() < request.limit()) {
            int want = request.limit() - out.size() + 1;      // 多取 1 条判 has_more
            List<WxEventLogEntity> rows = eventLogMapper.selectAfter(scanned, want);
            if (rows.isEmpty()) {
                break;
            }
            boolean exhausted = rows.size() < want;
            for (WxEventLogEntity row : rows) {
                if (types == null || types.contains(row.getEventType())) {
                    if (out.size() == request.limit()) {
                        full = true;
                        break;
                    }
                    out.add(dispatch(row));
                    delivered = row.getId();
                }
                scanned = row.getId();
            }
            if (full || exhausted) {
                break;
            }
        }
        if (fromTail && out.isEmpty()) {
            return PullBatch.empty();             // 从末尾起且暂无事件：调用方下一条仍可不带游标
        }
        return new PullBatch(out, encode(full ? delivered : scanned), full);
    }

    /**
     * 当前末尾的游标（不带游标的拉取由此起步）。调用方在首次取件时取一次并固定下来，
     * 长轮询期间用它复取——否则每次复取都重新取末尾，会漏掉等待期间到达的事件。
     */
    public String tailCursor() {
        return encode(eventLogMapper.selectMaxId());
    }

    @Override
    public List<String> signalKeys(MessagePrincipal principal, PullRequest request) {
        return List.of(PullWaiter.EVENT_KEY);
    }

    /** 游标之前的序号是否已超出保留期（保留期内最小序号比游标大 1 以上 = 中间有被清理的事件）。 */
    private boolean expired(long cursor) {
        long min = eventLogMapper.selectMinId();
        return min > 0 && cursor + 1 < min;
    }

    private MessageEnvelope dispatch(WxEventLogEntity row) {
        long ts = row.getCreatedAt() == null ? System.currentTimeMillis() : row.getCreatedAt().toInstant().toEpochMilli();
        return MessageEnvelope.dispatch(MessageIds.event(), row.getEventType(), String.valueOf(ts), null,
                String.valueOf(row.getId()), codec.parseTree(row.getData()));
    }

    /** 序号 → 游标。 */
    static String encode(long seq) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(String.valueOf(seq).getBytes(StandardCharsets.UTF_8));
    }

    /** 游标 → 序号；形态非法 → 10102。 */
    static long decode(String cursor) {
        String text;
        try {
            text = new String(Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            text = "";
        }
        if (!SEQ.matcher(text).matches()) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, "cursor 非法（须为上次返回的 next_cursor）");
        }
        return Long.parseLong(text);
    }
}
