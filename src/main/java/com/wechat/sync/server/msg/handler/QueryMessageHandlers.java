package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.msg.MessageHandlerRegistry;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.query.dto.SearchRequest;
import com.wechat.sync.server.query.service.QueryService;
import com.wechat.sync.server.status.service.StatusService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 查询类消息（admin，MESSAGE_API_DESIGN §5.3 #38–#47、#49）：会话、消息流、检索、联系人、群成员、附件元数据、
 * 去重统计、每日入库量、上报批次、运行状态。原查询参数逐个落进 {@code data}，缺省值与原 REST 一致
 * （{@code page=1}、{@code page_size=20}；可空参数缺失即不过滤）。
 *
 * <p>纯转发：过滤条件的解析与钳制（Cursor / Offset 分页、时区、模糊检索的转义）都在
 * {@link QueryService}；这里只做 {@code data} 字段到服务参数的对应。
 */
@Component
@RequiredArgsConstructor
public class QueryMessageHandlers implements MessageHandlerRegistry.Registrar {

    private final QueryService queryService;
    private final StatusService statusService;

    @Override
    public void register(MessageHandlerRegistry.Binding binding) {
        binding.on(MessageType.CHAT_LIST, (principal, data) -> queryService.chats(
                data.text("account"), data.optionalBoolean("is_group"), data.text("keyword"),
                data.longOr("page", 1), data.longOr("page_size", 20)));
        binding.on(MessageType.MESSAGE_LIST, (principal, data) -> queryService.messages(
                data.requiredText("chat_username"), data.text("account"), data.text("create_time_after"),
                data.text("create_time_before"), data.text("sender_username"), data.text("type_name"),
                data.text("cursor"), data.optionalInt("limit")));
        binding.on(MessageType.MESSAGE_SEARCH, (principal, data) ->
                queryService.search(data.bindOptional(SearchRequest.class)));
        binding.on(MessageType.MESSAGE_GET, (principal, data) ->
                queryService.messageDetail(data.requiredText("message_id")));
        binding.on(MessageType.CONTACT_LIST, (principal, data) -> queryService.contacts(
                data.text("account"), data.text("username"), data.stringList("usernames"), data.text("keyword"),
                data.longOr("page", 1), data.longOr("page_size", 20)));
        binding.on(MessageType.GROUP_MEMBER_LIST, (principal, data) -> queryService.groupMembers(
                data.requiredText("group_username"), data.text("account"), data.booleanOr("union", false),
                data.longOr("page", 1), data.longOr("page_size", 20)));
        binding.on(MessageType.ATTACHMENT_GET, (principal, data) ->
                queryService.attachment(data.requiredText("attachment_id")));
        binding.on(MessageType.STATISTIC_DEDUP, (principal, data) -> queryService.dedupStatistics(
                data.text("chat_username"), data.longOr("page", 1), data.longOr("page_size", 20)));
        binding.on(MessageType.STATISTIC_DAILY, (principal, data) -> queryService.dailyIngest(
                data.optionalInt("days"), data.optionalInt("tz_offset_minutes")));
        binding.on(MessageType.INGEST_BATCH_LIST, (principal, data) -> queryService.ingestBatches(
                data.text("account"), data.longOr("page", 1), data.longOr("page_size", 20)));
        binding.on(MessageType.STATUS_GET, (principal, data) -> statusService.status());
    }
}
