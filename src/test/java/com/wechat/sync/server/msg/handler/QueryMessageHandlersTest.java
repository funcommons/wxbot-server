package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.common.PageVO;
import com.wechat.sync.server.msg.MessageHandler;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.query.dto.CursorPageVO;
import com.wechat.sync.server.query.dto.QueryVOs;
import com.wechat.sync.server.query.dto.SearchRequest;
import com.wechat.sync.server.query.service.QueryService;
import com.wechat.sync.server.status.dto.StatusVOs;
import com.wechat.sync.server.status.service.StatusService;
import fun.commons.framework4j.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * 查询类处理器是纯转发（原 {@code QueryControllerTest} 搬过来）：原查询参数逐个落进 {@code data}，
 * 缺省值与原 REST 一致（{@code page=1}、{@code page_size=20}；可空参数缺失即不过滤）；
 * 原 {@code @RequestParam} 必填项缺失 → 10101，类型不符 → 10102。
 */
@ExtendWith(MockitoExtension.class)
class QueryMessageHandlersTest extends HandlerTestSupport {

    @Mock private QueryService queryService;
    @Mock private StatusService statusService;

    private Map<MessageType, MessageHandler> handlers;

    @BeforeEach
    void setUp() {
        handlers = registered(new QueryMessageHandlers(queryService, statusService));
    }

    private Object handle(MessageType type, String json) throws Exception {
        return handlers.get(type).handle(admin(), data(json));
    }

    @Test
    void chatListForwardsFiltersAndPagingWithTheRestDefaults() throws Exception {
        PageVO<QueryVOs.ChatVO> page = new PageVO<>(List.of(), 0, 1, 20, false);
        given(queryService.chats(null, null, null, 1L, 20L)).willReturn(page);
        given(queryService.chats("wxid_a", Boolean.TRUE, "客户", 2L, 50L)).willReturn(page);

        assertThat(handle(MessageType.CHAT_LIST, "{}")).as("缺省 page=1 / page_size=20，可空过滤不过滤").isSameAs(page);
        handle(MessageType.CHAT_LIST,
                "{\"account\":\"wxid_a\",\"is_group\":\"on\",\"keyword\":\"客户\",\"page\":2,\"page_size\":50}");
        verify(queryService).chats("wxid_a", Boolean.TRUE, "客户", 2L, 50L);
    }

    @Test
    void messageListForwardsTheEightParametersIncludingOptionalAccount() throws Exception {
        CursorPageVO<QueryVOs.MessageVO> cursorPage = new CursorPageVO<>(List.of(), "cur", true);
        given(queryService.messages("chat", "wxid_a", "after", "before", "sender", "type", "cur", 5))
                .willReturn(cursorPage);
        given(queryService.messages("chat", null, null, null, null, null, null, null)).willReturn(cursorPage);

        assertThat(handle(MessageType.MESSAGE_LIST, "{\"chat_username\":\"chat\",\"account\":\"wxid_a\","
                + "\"create_time_after\":\"after\",\"create_time_before\":\"before\",\"sender_username\":\"sender\","
                + "\"type_name\":\"type\",\"cursor\":\"cur\",\"limit\":5}")).isSameAs(cursorPage);
        assertThat(handle(MessageType.MESSAGE_LIST, "{\"chat_username\":\"chat\"}"))
                .as("account 缺失 = null，其余可选参数仍按原缺省").isSameAs(cursorPage);
        verify(queryService).messages("chat", null, null, null, null, null, null, null);

        assertThatThrownBy(() -> handle(MessageType.MESSAGE_LIST, "{\"limit\":5}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
    }

    @Test
    void messageSearchBindsTheBodyAndMessageGetNeedsAnId() throws Exception {
        CursorPageVO<QueryVOs.MessageVO> page = new CursorPageVO<>(List.of(), null, false);
        given(queryService.search(new SearchRequest("kw", "wxid_a", "room@chatroom", null, null, null, null, null, 20)))
                .willReturn(page);
        given(queryService.search(new SearchRequest(null, null, null, null, null, null, null, null, null)))
                .willReturn(page);

        assertThat(handle(MessageType.MESSAGE_SEARCH, "{\"q\":\"kw\",\"account\":\"wxid_a\","
                + "\"chat_username\":\"room@chatroom\",\"limit\":20}")).isSameAs(page);
        assertThat(handle(MessageType.MESSAGE_SEARCH, "{}")).as("可空请求体：全 null 的 SearchRequest").isSameAs(page);

        handle(MessageType.MESSAGE_GET, "{\"message_id\":\"383000000000000001\"}");
        verify(queryService).messageDetail("383000000000000001");
        assertThatThrownBy(() -> handle(MessageType.MESSAGE_GET, "{}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
    }

    @Test
    void contactAndGroupMemberListsForwardTheirFilters() throws Exception {
        PageVO<QueryVOs.ContactVO> contacts = new PageVO<>(List.of(), 0, 1, 20, false);
        given(queryService.contacts(null, null, null, null, 1L, 20L)).willReturn(contacts);
        given(queryService.contacts("wxid_a", "u", List.of("u1", "u2"), "k", 3L, 5L)).willReturn(contacts);
        PageVO<QueryVOs.GroupMemberVO> members = new PageVO<>(List.of(), 0, 1, 20, false);
        given(queryService.groupMembers("room@chatroom", null, false, 1L, 20L)).willReturn(members);
        given(queryService.groupMembers("room@chatroom", "wxid_a", true, 2L, 50L)).willReturn(members);

        assertThat(handle(MessageType.CONTACT_LIST, "{}")).isSameAs(contacts);
        handle(MessageType.CONTACT_LIST, "{\"account\":\"wxid_a\",\"username\":\"u\","
                + "\"usernames\":[\"u1\",\"u2\"],\"keyword\":\"k\",\"page\":3,\"page_size\":5}");
        verify(queryService).contacts("wxid_a", "u", List.of("u1", "u2"), "k", 3L, 5L);
        assertThatThrownBy(() -> handle(MessageType.CONTACT_LIST, "{\"usernames\":\"u1\"}"))
                .as("usernames 必须是数组")
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));

        assertThat(handle(MessageType.GROUP_MEMBER_LIST, "{\"group_username\":\"room@chatroom\"}"))
                .as("union 缺省 false").isSameAs(members);
        handle(MessageType.GROUP_MEMBER_LIST, "{\"group_username\":\"room@chatroom\",\"account\":\"wxid_a\","
                + "\"union\":\"on\",\"page\":2,\"page_size\":50}");
        verify(queryService).groupMembers("room@chatroom", "wxid_a", true, 2L, 50L);
        assertThatThrownBy(() -> handle(MessageType.GROUP_MEMBER_LIST, "{}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
    }

    @Test
    void statisticsBatchListAndStatusForwardTheirArguments() throws Exception {
        PageVO<QueryVOs.DedupVO> dedup = new PageVO<>(List.of(), 0, 2, 10, false);
        given(queryService.dedupStatistics("room@chatroom", 2L, 10L)).willReturn(dedup);
        given(queryService.dedupStatistics(null, 1L, 20L)).willReturn(dedup);
        assertThat(handle(MessageType.STATISTIC_DEDUP, "{\"chat_username\":\"room@chatroom\",\"page\":2,\"page_size\":10}"))
                .isSameAs(dedup);
        assertThat(handle(MessageType.STATISTIC_DEDUP, "{}")).isSameAs(dedup);

        given(queryService.dailyIngest(7, 480)).willReturn(new QueryVOs.DailyIngestVO(7, "+08:00", List.of()));
        given(queryService.dailyIngest(null, null)).willReturn(new QueryVOs.DailyIngestVO(7, "+08:00", List.of()));
        handle(MessageType.STATISTIC_DAILY, "{\"days\":7,\"tz_offset_minutes\":480}");
        verify(queryService).dailyIngest(7, 480);
        handle(MessageType.STATISTIC_DAILY, "{}");
        verify(queryService).dailyIngest(null, null);
        assertThatThrownBy(() -> handle(MessageType.STATISTIC_DAILY, "{\"days\":\"abc\"}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));

        handle(MessageType.ATTACHMENT_GET, "{\"attachment_id\":\"383000000000000003\"}");
        verify(queryService).attachment("383000000000000003");

        PageVO<QueryVOs.IngestBatchVO> batches = new PageVO<>(List.of(), 0, 1, 20, false);
        given(queryService.ingestBatches("wxid_a", 1L, 20L)).willReturn(batches);
        assertThat(handle(MessageType.INGEST_BATCH_LIST, "{\"account\":\"wxid_a\"}")).isSameAs(batches);

        StatusVOs.StatusVO status = new StatusVOs.StatusVO(List.of(), 0, 0, List.of(), null);
        given(statusService.status()).willReturn(status);
        assertThat(handle(MessageType.STATUS_GET, "{\"ignored\":\"extra fields are tolerated\"}")).isSameAs(status);
        verify(statusService).status();
    }
}
