package com.wechat.sync.server.msg.event.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wechat.sync.server.msg.event.entity.WxEventLogEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * wx_event_log Mapper：事件流发件箱（MESSAGE_API_DESIGN §9 实现要点 1）。
 *
 * <p>写入协议：{@link #acquireOrderLock} → {@link #insertBatch}，两步在同一个事务里
 * （事务由 {@code DomainEvents} 用 NESTED 传播开出来，或并入调用方的业务事务）。
 * advisory xact lock 持有到事务结束，后到的事务在取号前排队——这就是「id 序 = 提交序」的全部机制。
 */
public interface WxEventLogMapper extends BaseMapper<WxEventLogEntity> {

    /**
     * 取事务级 advisory lock（常量键见 {@code DomainEvents.ORDER_LOCK_KEY}）。
     * 每次调用后紧跟一条 INSERT（会清空 SqlSession 一级缓存），所以同一事务里再次取锁也会真的执行；advisory 锁可重入，重复取无副作用。
     *
     * <p>返回类型必须是具体类型：{@code pg_advisory_xact_lock} 的 SQL 返回值是 {@code void}，方法若声明成
     * {@code void} 返回，MyBatis 会按「返回 void 类型的结果」去映射这一列而报
     * {@code No constructor found in void matching [java.lang.String]}——集成测试实测踩到（事件全部落不了盘）。
     * 这里接成 String（恒为 null）并丢弃即可。
     */
    @Select("SELECT pg_advisory_xact_lock(#{key})")
    String acquireOrderLock(@Param("key") long key);

    /** 批量落事件（VALUES 顺序即 id 顺序）。 */
    @Insert("""
            <script>
            INSERT INTO wx_event_log (event_type, data) VALUES
            <foreach collection="events" item="e" separator=",">
                (#{e.eventType}, #{e.data}::jsonb)
            </foreach>
            </script>
            """)
    int insertBatch(@Param("events") List<WxEventLogEntity> events);

    /** 当前最大事件序号（空表为 0）：不带游标首次拉取的起点。 */
    @Select("SELECT COALESCE(MAX(id), 0) FROM wx_event_log")
    long selectMaxId();

    /** 保留期内最小事件序号（空表为 0）：游标是否过期的判据。 */
    @Select("SELECT COALESCE(MIN(id), 0) FROM wx_event_log")
    long selectMinId();

    /** 游标读取：严格按 id 升序（id 序 = 提交序，见类注释）。 */
    @Select("""
            SELECT id, event_type, data, created_at
              FROM wx_event_log
             WHERE id > #{afterId}
             ORDER BY id
             LIMIT #{limit}
            """)
    List<WxEventLogEntity> selectAfter(@Param("afterId") long afterId, @Param("limit") int limit);

    /** 保留期清理（每日一批）：删除 {@code created_at} 早于 {@code before} 的最早 {@code cap} 行，返回删除行数。 */
    @Delete("""
            DELETE FROM wx_event_log
             WHERE id IN (SELECT id FROM wx_event_log
                           WHERE created_at < #{before}
                           ORDER BY created_at
                           LIMIT #{cap})
            """)
    int deleteOlderThan(@Param("before") OffsetDateTime before, @Param("cap") int cap);
}
