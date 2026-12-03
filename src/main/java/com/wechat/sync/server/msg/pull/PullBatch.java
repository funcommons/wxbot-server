package com.wechat.sync.server.msg.pull;

import com.wechat.sync.server.msg.MessageEnvelope;

import java.util.List;

/**
 * 一次取件的结果：若干下发信封 + 游标位置。
 *
 * @param messages   下发消息（每条是完整信封）
 * @param nextCursor 仅 {@code event} 流有值：下一批的 {@code cursor}（本批最后一条之后的进度）
 * @param hasMore    是否还有可取消息（提示性）
 */
public record PullBatch(List<MessageEnvelope> messages, String nextCursor, boolean hasMore) {

    private static final PullBatch NONE = new PullBatch(List.of(), null, false);

    /** 没有可取消息。 */
    public boolean isEmpty() {
        return messages.isEmpty();
    }

    /** 空结果（租约型流超时用）。 */
    public static PullBatch empty() {
        return NONE;
    }

    /** 空结果但带游标（事件流超时用：进度不丢，客户端用同一个 cursor 续拉）。 */
    public static PullBatch emptyAt(String cursor) {
        return cursor == null ? NONE : new PullBatch(List.of(), cursor, false);
    }
}
