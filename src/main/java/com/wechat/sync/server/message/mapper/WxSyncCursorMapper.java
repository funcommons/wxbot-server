package com.wechat.sync.server.message.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wechat.sync.server.message.entity.WxSyncCursorEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;

/** wx_sync_cursor Mapper（镜像 upsert 走 service 先查后插/改）。 */
public interface WxSyncCursorMapper extends BaseMapper<WxSyncCursorEntity> {

    /**
     * {@link #selectLastSynced} 的投影行。组件按<b>位置</b>绑定结果集的列（MyBatis 构造器自动映射，
     * {@code WxStatusMapper.subscriptionDeliveryStats} 同款）——改 SELECT 的列序必须同步改这里。
     * 刻意不用 {@code Map<String, Object>} 承接：那样 timestamptz 列会按 {@code ObjectTypeHandler} 取成
     * {@code java.sql.Timestamp}，下游按 {@code OffsetDateTime} 取值会静默落空。
     */
    record LastSynced(String account, OffsetDateTime lastSyncAt) {
    }

    /**
     * 各账号游标镜像里最新的同步时间：账号 → 最近一次有消息批落库（游标推进）的时间；没有任何游标的
     * 账号不出行。
     *
     * <p>对外的「最近同步时间」统一从这里取。{@code wx_account.last_sync_at} 列从建表起就没有写入方
     * （心跳只写 last_seen_at，消息 ingest 只刷新游标行自己的 last_sync_at），读它永远是空——
     * 2026-12-03 与 wxbot-helper 联调时发现，账号一直在同步而 account.get / status.get 的
     * last_sync_at 恒为 null。
     */
    @Select("<script>SELECT account, max(last_sync_at) FROM wx_sync_cursor WHERE account IN "
            + "<foreach collection='accounts' item='a' open='(' separator=',' close=')'>#{a}</foreach> "
            + "GROUP BY account</script>")
    List<LastSynced> selectLastSynced(@Param("accounts") Collection<String> accounts);
}
