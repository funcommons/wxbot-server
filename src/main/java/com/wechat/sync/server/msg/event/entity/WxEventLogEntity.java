package com.wechat.sync.server.msg.event.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.wechat.sync.server.common.JsonbTypeHandler;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * wx_event_log 行：事件流的发件箱（MESSAGE_API_DESIGN §5.5 / ADR-10）。
 *
 * <p>与业务表不同，主键是 {@code BIGSERIAL}（数据库自增）而不是雪花：id 就是事件序号与游标，
 * 写入方先取事务级 advisory lock（{@code DomainEvents.ORDER_LOCK_KEY}）再落行，
 * 所以 id 顺序等于提交顺序，按 {@code id > cursor} 读取不会漏事件。
 */
@Data
@TableName(value = "wx_event_log", autoResultMap = true)
public class WxEventLogEntity {

    /** 事件序号（= 下发信封的 seq / 游标位置） */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** message.created | task.changed | delivery.changed */
    private String eventType;

    /** 事件载荷（线上形态：snake_case，Long 已是字符串） */
    @TableField(typeHandler = JsonbTypeHandler.class)
    private String data;

    private OffsetDateTime createdAt;
}
