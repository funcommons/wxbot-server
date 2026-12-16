package com.wechat.sync.server.account.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wechat.sync.server.account.dto.AccountTaskStatsRow;
import com.wechat.sync.server.account.entity.WxAccountEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

/** wx_account Mapper + 账号页所需的跨表只读摘要。 */
public interface WxAccountMapper extends BaseMapper<WxAccountEntity> {

    /** 一页账号一次聚合，避免逐行 N+1；账号集合由服务层保证非空。 */
    @Select("""
            <script>
            SELECT account,
                   count(*) FILTER (WHERE status = 'PENDING') AS pending,
                   count(*) FILTER (WHERE status IN ('DISPATCHED', 'RUNNING')) AS running,
                   count(*) FILTER (WHERE status = 'DEAD') AS dead
              FROM wx_task
             WHERE is_deleted = 0
               AND account IN
               <foreach collection="accounts" item="account" open="(" separator="," close=")">#{account}</foreach>
             GROUP BY account
            </script>
            """)
    List<AccountTaskStatsRow> selectTaskStats(@Param("accounts") Collection<String> accounts);
}
