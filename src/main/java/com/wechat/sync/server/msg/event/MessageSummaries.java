package com.wechat.sync.server.msg.event;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wechat.sync.server.message.entity.WxMessageAttachmentEntity;
import com.wechat.sync.server.message.entity.WxMessageEntity;
import com.wechat.sync.server.message.entity.WxMessageSourceRelEntity;
import com.wechat.sync.server.message.mapper.WxMessageAttachmentMapper;
import com.wechat.sync.server.message.mapper.WxMessageMapper;
import com.wechat.sync.server.message.mapper.WxMessageSourceRelMapper;
import com.wechat.sync.server.msg.MessageProperties;
import com.wechat.sync.server.subscription.service.DeliveryVOs;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * {@code message.created} 事件的载荷组装：消息字段与 {@code delivery.dispatch.data.message}
 * （{@link DeliveryVOs.DeliveryMessageVO}）一致，另加 {@code source_accounts} 供管理台按账号隔离同名会话。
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
    private final WxMessageSourceRelMapper sourceRelMapper;
    private final WxMessageAttachmentMapper attachmentMapper;
    private final MessageProperties properties;

    /** 管理台实时消息：来源账号是过滤依据，缺省旧事件没有该字段时前端在账号视图里宁可不追加。 */
    public record MessageCreatedVO(Long id, String dedupKey, String chatUsername, Boolean isGroup,
                                   String senderUsername, String typeCode, String typeName,
                                   String body, Long createTimeRaw, Boolean isRevoked,
                                   List<DeliveryVOs.DeliveryAttachmentVO> attachments,
                                   List<String> sourceAccounts) {
        public MessageCreatedVO {
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
            sourceAccounts = sourceAccounts == null ? List.of() : List.copyOf(sourceAccounts);
        }
    }

    /** 新鲜消息的摘要（按 id 升序）；没有新鲜消息返回空表。 */
    public List<MessageCreatedVO> fresh(Collection<Long> messageIds) {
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
        Map<Long, List<String>> sources = sourceAccounts(ids);
        List<MessageCreatedVO> out = new ArrayList<>(rows.size());
        for (WxMessageEntity m : rows) {
            out.add(new MessageCreatedVO(m.getId(), m.getDedupKey(), m.getChatUsername(),
                    m.getIsGroup(), m.getSenderUsername(), m.getTypeCode(), m.getTypeName(), m.getBody(),
                    m.getCreateTimeRaw(), m.getIsRevoked(), attachments.getOrDefault(m.getId(), List.of()),
                    sources.getOrDefault(m.getId(), List.of()).stream().distinct().sorted().toList()));
        }
        return out;
    }

    /** 来源关系按 messageId 分组；整批 IN，不在逐条消息上发 N+1 查询。 */
    private Map<Long, List<String>> sourceAccounts(List<Long> ids) {
        Map<Long, List<String>> grouped = new HashMap<>();
        for (int i = 0; i < ids.size(); i += CHUNK) {
            List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + CHUNK));
            List<WxMessageSourceRelEntity> rels = sourceRelMapper.selectList(
                    new LambdaQueryWrapper<WxMessageSourceRelEntity>()
                            .select(WxMessageSourceRelEntity::getMessageId, WxMessageSourceRelEntity::getAccount)
                            .in(WxMessageSourceRelEntity::getMessageId, chunk));
            for (WxMessageSourceRelEntity rel : rels) {
                if (rel.getMessageId() != null && rel.getAccount() != null) {
                    grouped.computeIfAbsent(rel.getMessageId(), k -> new ArrayList<>()).add(rel.getAccount());
                }
            }
        }
        return grouped;
    }

    /** 附件元数据按 messageId 分组（口径同 DeliveryService.selectAttachments：仅 kind/tier/md5/size）。 */
    private Map<Long, List<DeliveryVOs.DeliveryAttachmentVO>> attachments(List<WxMessageEntity> rows) {
        List<Long> ids = rows.stream().map(WxMessageEntity::getId).toList();
        Map<Long, List<DeliveryVOs.DeliveryAttachmentVO>> grouped = new HashMap<>();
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
