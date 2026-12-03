package com.wechat.sync.server.msg.event;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wechat.sync.server.message.entity.WxMessageAttachmentEntity;
import com.wechat.sync.server.message.entity.WxMessageEntity;
import com.wechat.sync.server.message.mapper.WxMessageAttachmentMapper;
import com.wechat.sync.server.message.mapper.WxMessageMapper;
import com.wechat.sync.server.msg.MessageProperties;
import com.wechat.sync.server.subscription.service.DeliveryVOs;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * {@code message.created} 事件的载荷组装：结构与 {@code delivery.dispatch.data.message}
 * （{@link DeliveryVOs.DeliveryMessageVO}）逐字段相同，聊天页拿到的摘要可直接复用同一套渲染。
 *
 * <p>只保留「新鲜」消息：{@code create_time} 落在 {@code wx-sync.msg.event.fresh-window-seconds}
 * 内的才产生事件——历史回填（客户端首次全量同步一个会话）一次能插入上万条旧消息，
 * 逐条发事件只会把事件流刷成噪声，而它们对「实时追加」没有意义。
 *
 * <p>被 {@link DomainEvents} 在消息入库事务内调用，读到的是同一事务里刚写入的行。
 */
@Component
@RequiredArgsConstructor
public class MessageSummaries {

    /** IN 列表分块大小（口径同 MessagesIngestService.CHUNK）。 */
    private static final int CHUNK = 500;

    private final WxMessageMapper messageMapper;
    private final WxMessageAttachmentMapper attachmentMapper;
    private final MessageProperties properties;

    /** 新鲜消息的摘要（按 id 升序）；没有新鲜消息返回空表。 */
    public List<DeliveryVOs.DeliveryMessageVO> fresh(Collection<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>(messageIds);
        OffsetDateTime cutoff = OffsetDateTime.now().minusSeconds(properties.getEvent().getFreshWindowSeconds());
        List<WxMessageEntity> rows = new ArrayList<>(ids.size());
        for (int i = 0; i < ids.size(); i += CHUNK) {
            rows.addAll(messageMapper.selectList(new LambdaQueryWrapper<WxMessageEntity>()
                    .in(WxMessageEntity::getId, ids.subList(i, Math.min(ids.size(), i + CHUNK)))
                    .ge(WxMessageEntity::getCreateTime, cutoff)
                    .orderByAsc(WxMessageEntity::getId)));
        }
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, List<DeliveryVOs.DeliveryAttachmentVO>> attachments = attachments(rows);
        List<DeliveryVOs.DeliveryMessageVO> out = new ArrayList<>(rows.size());
        for (WxMessageEntity m : rows) {
            out.add(new DeliveryVOs.DeliveryMessageVO(m.getId(), m.getDedupKey(), m.getChatUsername(),
                    m.getIsGroup(), m.getSenderUsername(), m.getTypeCode(), m.getTypeName(), m.getBody(),
                    m.getCreateTimeRaw(), m.getIsRevoked(),
                    attachments.getOrDefault(m.getId(), List.of())));
        }
        return out;
    }

    /** 附件元数据按 messageId 分组（口径同 DeliveryService.selectAttachments：仅 kind/tier/md5/size）。 */
    private Map<Long, List<DeliveryVOs.DeliveryAttachmentVO>> attachments(List<WxMessageEntity> rows) {
        List<Long> ids = rows.stream().map(WxMessageEntity::getId).toList();
        Map<Long, List<DeliveryVOs.DeliveryAttachmentVO>> grouped = new java.util.HashMap<>();
        for (int i = 0; i < ids.size(); i += CHUNK) {
            List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + CHUNK));
            grouped.putAll(attachmentMapper.selectList(new LambdaQueryWrapper<WxMessageAttachmentEntity>()
                            .in(WxMessageAttachmentEntity::getMessageId, chunk))
                    .stream()
                    .collect(Collectors.groupingBy(WxMessageAttachmentEntity::getMessageId,
                            Collectors.mapping(r -> new DeliveryVOs.DeliveryAttachmentVO(
                                            r.getKind(), r.getTier(), r.getMd5(), r.getSize()),
                                    Collectors.toList()))));
        }
        return grouped;
    }
}
