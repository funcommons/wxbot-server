package com.wechat.sync.server.account.dto;

import com.wechat.sync.server.account.entity.WxAccountEntity;

import java.time.OffsetDateTime;
import java.util.Map;

/**
 * 账号视图（API_DESIGN §5.1 / §6）。字段驼峰命名，线上由 framework4j-web 转 snake_case，
 * {@code id}（Long）自动转 String。
 *
 * @param lastSyncAt 最近一次有消息批落库（游标推进）的时间——取自游标镜像 {@code wx_sync_cursor}，
 *                   不是 {@code wx_account.last_sync_at}（那一列没有写入方）；只靠心跳 / 关系上报
 *                   不会推进，活性看 {@code lastSeenAt}
 */
public record AccountVO(
        Long id,
        String account,
        String wxid,
        String hostname,
        String clientVersion,
        OffsetDateTime lastSyncAt,
        OffsetDateTime lastSeenAt,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {

    public static AccountVO from(WxAccountEntity e) {
        return new AccountVO(e.getId(), e.getAccount(), e.getWxid(), e.getHostname(), e.getClientVersion(),
                null, e.getLastSeenAt(), e.getCreatedAt(), e.getUpdatedAt());
    }

    /** 从「账号 → 最近同步时间」的映射里取自己那一个，带上（查不到仍是 null）。 */
    public AccountVO withLastSynced(Map<String, OffsetDateTime> synced) {
        return new AccountVO(id, account, wxid, hostname, clientVersion, synced.get(account), lastSeenAt,
                createdAt, updatedAt);
    }
}
