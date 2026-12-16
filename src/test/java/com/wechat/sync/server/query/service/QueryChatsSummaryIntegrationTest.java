package com.wechat.sync.server.query.service;

import com.wechat.sync.server.common.PageVO;
import com.wechat.sync.server.query.dto.QueryVOs;
import com.wechat.sync.server.query.mapper.WxMessageQueryMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * §5.2 会话列表真库集成：每会话取最新一条（同刻按 id 决胜）、body 截 200、账号过滤不被别的账号的
 * 更新消息顶掉、无时间会话排末且不被当成最新一条、查无消息仍出一行；会话行与「只有消息」的会话
 * 合成一张表（合并规则见 {@link WxMessageQueryMapper#pageChats}）。
 *
 * <p><b>数据卫生</b>（先例 SubscriptionDeliveryIntegrationTest 口径）：会话 {@code t12chatsum_*}、
 * dedup_key {@code t12chatsum:}、账号 {@code wxid_t12chatsum*}——全部带独占前缀，前后各清一次。
 * 直写 wx_message / wx_conversation 而不走 ingest：避免触发真实消费者的投递钩子；正文与发送者刻意不含数字 1
 * （库里有启用的 keyword=1 订阅），投递表仍按 message_id 兜底清理。
 */
@SpringBootTest(properties = "spring.test.context.failure.threshold=2")
class QueryChatsSummaryIntegrationTest {

    private static final String P = "t12chatsum_";
    private static final String KEY_PREFIX = P.replace('_', ':');
    private static final String ACC = "wxid_" + P + "me";
    private static final String ACC_OTHER = "wxid_" + P + "other";
    private static final String CHAT_ROOM = P + "room@chatroom";
    private static final String CHAT_TIE = P + "tie@chatroom";
    private static final String CHAT_LONG = P + "long";
    private static final String CHAT_MINE = P + "mine";
    private static final String CHAT_NOTIME = P + "notime@chatroom";
    private static final String CHAT_AHEAD = P + "ahead@chatroom";
    private static final String CHAT_CONV_ONLY = P + "convonly@chatroom";
    private static final String CHAT_STALE = P + "stale@chatroom";
    private static final String CHAT_PARTIAL = P + "partial@chatroom";
    /** 微信 4.x 带高位标志的 appmsg 类型码（&amp; 0xFFFFFFFF = 49） */
    private static final String TC_APPMSG_HI = "244813135921";

    @Autowired private QueryService queryService;
    @Autowired private WxMessageQueryMapper messageQueryMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    @BeforeEach
    @AfterEach
    void cleanup() {
        jdbcTemplate.update("DELETE FROM wx_subscription_delivery WHERE message_id IN "
                + "(SELECT id FROM wx_message WHERE chat_username LIKE ?)", P + "%");
        jdbcTemplate.update("DELETE FROM wx_message_source_rel WHERE account IN (?, ?) OR chat_username LIKE ?",
                ACC, ACC_OTHER, P + "%");
        jdbcTemplate.update("DELETE FROM wx_conversation WHERE account IN (?, ?) OR username LIKE ?",
                ACC, ACC_OTHER, P + "%");
        jdbcTemplate.update("DELETE FROM wx_message WHERE chat_username LIKE ?", P + "%");
    }

    @Test
    void summaryTakesEachChatsNewestMessageTruncatesBodyAndHonoursAccountFilter() {
        OffsetDateTime now = OffsetDateTime.now();
        // room：旧文本 + 新卡片 → 摘要是卡片那一条
        String card = "<msg><appmsg><title>card</title></appmsg></msg>";
        insert("a:old", CHAT_ROOM, "wxid_qa", "1", "old", now.minusHours(2));
        insert("a:card", CHAT_ROOM, "wxid_qa", TC_APPMSG_HI, card, now.minusHours(1));
        // tie：同一时刻两条 → 后写入（id 大）的为准
        OffsetDateTime tie = now.minusMinutes(40);
        insert("b:tie-first", CHAT_TIE, "wxid_qa", "1", "first", tie);
        insert("b:tie-second", CHAT_TIE, "wxid_qa", "1", "second", tie);
        // long：300 字符正文 → 截 200
        insert("c:long", CHAT_LONG, "wxid_qb", "1", "x".repeat(300), now.minusMinutes(30));
        // mine：两条消息分属两个账号上报，较新的那条不是 ACC 上报的
        long mineOld = insert("d:mine", CHAT_MINE, "wxid_qa", "1", "mine", now.minusHours(3));
        long theirsNew = insert("e:theirs", CHAT_MINE, "wxid_qb", "1", "theirs", now.minusHours(1));
        source(ACC, CHAT_MINE, mineOld, 9301);
        source(ACC_OTHER, CHAT_MINE, theirsNew, 9302);
        // notime：只有无时间行（测试夹具形态）
        insert("f:notime", CHAT_NOTIME, "wxid_qa", "1", "zz", null);

        PageVO<QueryVOs.ChatVO> all = queryService.chats(null, null, P, 1, 200);
        List<QueryVOs.ChatVO> rows = all.list();
        Map<String, QueryVOs.ChatVO> byChat = byChat(rows);

        assertThat(byChat).containsKeys(CHAT_ROOM, CHAT_TIE, CHAT_LONG, CHAT_MINE, CHAT_NOTIME);
        assertThat(byChat.get(CHAT_ROOM).account()).as("无来源关系的旧数据仍显示，但不猜发送账号").isNull();
        QueryVOs.ChatVO room = byChat.get(CHAT_ROOM);
        assertThat(room.isGroup()).isTrue();
        assertThat(room.messageCount()).isEqualTo(2L);
        assertThat(room.lastSenderUsername()).isEqualTo("wxid_qa");
        assertThat(room.lastTypeCode()).isEqualTo(TC_APPMSG_HI);
        assertThat(room.lastBody()).isEqualTo(card);
        assertThat(byChat.get(CHAT_TIE).lastBody()).isEqualTo("second");
        assertThat(byChat.get(CHAT_LONG).lastBody()).isEqualTo("x".repeat(200));
        assertThat(rows).filteredOn(c -> c.username().equals(CHAT_MINE)).hasSize(2);
        assertThat(rows).filteredOn(c -> c.username().equals(CHAT_MINE) && ACC.equals(c.account()))
                .singleElement().satisfies(c -> assertThat(c.lastBody()).isEqualTo("mine"));
        assertThat(rows).filteredOn(c -> c.username().equals(CHAT_MINE) && ACC_OTHER.equals(c.account()))
                .singleElement().satisfies(c -> assertThat(c.lastBody()).isEqualTo("theirs"));

        // 无时间行不算最新一条：仅有无时间行的会话没有摘要
        QueryVOs.ChatVO noTime = byChat.get(CHAT_NOTIME);
        assertThat(noTime.lastMessageAt()).isNull();
        assertThat(noTime.messageCount()).isEqualTo(1L);
        assertThat(noTime.lastBody()).isNull();

        // 排序：无时间会话排在全部有时间会话之后。库里可能还有别的无时间会话（种子数据），
        // 所以断言的是「分界」——第一个无时间会话之前全有时间、从它起全没有——而不是 CHAT_NOTIME 的下标
        int noTimeAt = index(rows, CHAT_NOTIME);
        assertThat(noTimeAt).isGreaterThan(index(rows, CHAT_ROOM));
        int firstUntimed = 0;
        while (firstUntimed < rows.size() && rows.get(firstUntimed).lastMessageAt() != null) {
            firstUntimed++;
        }
        assertThat(noTimeAt).isGreaterThanOrEqualTo(firstUntimed);
        assertThat(rows.subList(firstUntimed, rows.size())).allMatch(c -> c.lastMessageAt() == null);

        // 账号过滤：只见 ACC 上报的会话，摘要也只取 ACC 上报的最新一条
        PageVO<QueryVOs.ChatVO> mine = queryService.chats(ACC, null, 1, 200);
        assertThat(mine.total()).isEqualTo(1);
        assertThat(mine.list()).extracting(QueryVOs.ChatVO::username).containsExactly(CHAT_MINE);
        assertThat(mine.list().get(0).lastBody()).isEqualTo("mine");

        // 查无消息的会话仍出一行（摘要列皆 null）
        String noSuchChat = P + "nosuch@chatroom";
        List<WxMessageQueryMapper.ChatLastRow> none =
                messageQueryMapper.lastMessagesByChats(List.of(new WxMessageQueryMapper.ChatScope(null, noSuchChat)));
        assertThat(none).hasSize(1);
        assertThat(none.get(0).getChatUsername()).isEqualTo(noSuchChat);
        assertThat(none.get(0).getBody()).isNull();
        assertThat(none.get(0).getSenderUsername()).isNull();
    }

    /**
     * 会话行与「只有消息、没有会话行」的会话同列一张表——只要库里有一个账号上报过会话，
     * 不上报会话层的账号那些有消息的会话不能从列表里消失：
     * <ul>
     *   <li>有会话行的出行本身（id / 账号保留）；最近时间取「会话行上报的」与「消息里实际最新的」较晚者；</li>
     *   <li>没有会话行的由消息合成一行（没有 id）；</li>
     *   <li>按账号过滤时「有没有会话行」按该账号算——别的账号有会话行不算它有；
     *       「全部账号」时每个「账号 + 会话」只出一次；另一个账号有同名行不会吞掉消息合成行。</li>
     * </ul>
     */
    @Test
    void conversationRowsAndMessageOnlyChatsShareOneList() {
        OffsetDateTime now = OffsetDateTime.now();
        // ahead：会话行上报的最近时间（5 分钟前）比已同步的消息（3 小时前）还新 → 以上报的为准，排最前
        conversation(ACC, CHAT_AHEAD, now.minusMinutes(5));
        source(ACC, CHAT_AHEAD, insert("g:ahead", CHAT_AHEAD, "wxid_qa", "1", "old", now.minusHours(3)), 9310);
        // convonly：只有会话行，还没有消息
        conversation(ACC, CHAT_CONV_ONLY, now.minusMinutes(10));
        // stale：会话行还停在 5 天前，实际消息是 1 小时前 → 新消息把它顶上来
        long staleId = conversation(ACC, CHAT_STALE, now.minusDays(5));
        source(ACC, CHAT_STALE, insert("g:stale", CHAT_STALE, "wxid_qa", "1", "fresh", now.minusMinutes(60)), 9311);
        // mine：ACC 有消息、没有会话行 → 合成一行
        source(ACC, CHAT_MINE, insert("h:mine", CHAT_MINE, "wxid_qa", "1", "mine", now.minusMinutes(30)), 9312);
        // partial：别的账号（ACC_OTHER）有会话行，ACC 只有消息
        long otherId = conversation(ACC_OTHER, CHAT_PARTIAL, now.minusMinutes(15));
        source(ACC, CHAT_PARTIAL, insert("i:partial", CHAT_PARTIAL, "wxid_qa", "1", "partial", now.minusMinutes(15)),
                9313);

        // ---- 账号视角（ACC）：五个会话，按最近一条从新到旧；有会话行的保留 id，没有的没有 id
        PageVO<QueryVOs.ChatVO> view = queryService.chats(ACC, null, 1, 200);
        assertThat(view.total()).isEqualTo(5);
        assertThat(view.list()).extracting(QueryVOs.ChatVO::username).containsExactly(
                CHAT_AHEAD, CHAT_CONV_ONLY, CHAT_PARTIAL, CHAT_MINE, CHAT_STALE);
        Map<String, QueryVOs.ChatVO> byChat = byChat(view.list());
        assertThat(byChat.get(CHAT_AHEAD).id()).isNotNull();
        assertThat(byChat.get(CHAT_AHEAD).account()).isEqualTo(ACC);
        about(byChat.get(CHAT_AHEAD).lastMessageAt(), now.minusMinutes(5));
        assertThat(byChat.get(CHAT_CONV_ONLY).messageCount()).isZero();
        assertThat(byChat.get(CHAT_STALE).id()).isEqualTo(staleId);
        about(byChat.get(CHAT_STALE).lastMessageAt(), now.minusMinutes(60), "会话行没刷新时，按消息里实际最新的时间排");
        assertThat(byChat.get(CHAT_MINE).id()).isNull();
        assertThat(byChat.get(CHAT_MINE).account()).isEqualTo(ACC);
        assertThat(byChat.get(CHAT_MINE).messageCount()).isEqualTo(1L);
        assertThat(byChat.get(CHAT_PARTIAL).id())
                .as("别的账号有会话行，不算 ACC 有").isNull();
        assertThat(byChat.get(CHAT_PARTIAL).account()).isEqualTo(ACC);

        // ---- 翻页：每页都带同一个总数，翻过末页也还是它
        PageVO<QueryVOs.ChatVO> first = queryService.chats(ACC, null, 1, 2);
        assertThat(first.total()).isEqualTo(5);
        assertThat(first.list()).extracting(QueryVOs.ChatVO::username).containsExactly(CHAT_AHEAD, CHAT_CONV_ONLY);
        PageVO<QueryVOs.ChatVO> second = queryService.chats(ACC, null, 2, 2);
        assertThat(second.total()).isEqualTo(5);
        assertThat(second.list()).extracting(QueryVOs.ChatVO::username).containsExactly(CHAT_PARTIAL, CHAT_MINE);
        PageVO<QueryVOs.ChatVO> last = queryService.chats(ACC, null, 3, 2);
        assertThat(last.total()).isEqualTo(5);
        assertThat(last.list()).extracting(QueryVOs.ChatVO::username).containsExactly(CHAT_STALE);
        assertThat(last.hasMore()).isFalse();
        PageVO<QueryVOs.ChatVO> past = queryService.chats(ACC, null, 4, 2);
        assertThat(past.list()).isEmpty();
        assertThat(past.total()).as("翻过末页：页内无行，总数照实").isEqualTo(5);

        // ---- 全部账号：每个「账号 + 会话」只出一次；partial 的 ACC_OTHER 会话行与 ACC 消息合成行都保留
        List<QueryVOs.ChatVO> all = queryService.chats(null, null, P, 1, 200).list().stream()
                .filter(c -> c.username().startsWith(P)).toList();
        assertThat(all).extracting(QueryVOs.ChatVO::username).containsExactlyInAnyOrder(
                CHAT_AHEAD, CHAT_CONV_ONLY, CHAT_STALE, CHAT_MINE, CHAT_PARTIAL, CHAT_PARTIAL);
        assertThat(all).filteredOn(c -> c.username().equals(CHAT_PARTIAL) && ACC_OTHER.equals(c.account()))
                .singleElement()
                .satisfies(c -> assertThat(c.id()).isEqualTo(otherId));
        assertThat(all).filteredOn(c -> c.username().equals(CHAT_PARTIAL) && ACC.equals(c.account()))
                .singleElement()
                .satisfies(c -> {
                    assertThat(c.id()).isNull();
                    assertThat(c.lastBody()).isEqualTo("partial");
                });
        assertThat(all).filteredOn(c -> c.username().equals(CHAT_MINE))
                .singleElement()
                .satisfies(c -> {
                    assertThat(c.id()).isNull();
                    assertThat(c.account()).isEqualTo(ACC);
                });

        // ---- 类型过滤对两种来源都生效
        List<String> allGroups = names(queryService.chats(null, Boolean.TRUE, P, 1, 200));
        assertThat(allGroups).contains(CHAT_AHEAD, CHAT_CONV_ONLY, CHAT_STALE, CHAT_PARTIAL)
                .doesNotContain(CHAT_MINE);
        assertThat(allGroups).filteredOn(CHAT_PARTIAL::equals).hasSize(2);
        assertThat(names(queryService.chats(null, Boolean.FALSE, P, 1, 200))).containsExactly(CHAT_MINE);
    }

    /** 两个时刻相差不到 1 分钟即视为相等（库里的时间精度是微秒，夹具与断言各取了一次「现在」）。 */
    private static void about(OffsetDateTime actual, OffsetDateTime expected, String... description) {
        assertThat(actual).as(description.length == 0 ? "时刻" : description[0]).isNotNull();
        assertThat(Duration.between(expected.toInstant(), actual.toInstant()).abs())
                .as(description.length == 0 ? "与预期的时刻相差" : description[0])
                .isLessThan(Duration.ofMinutes(1));
    }

    private static List<String> names(PageVO<QueryVOs.ChatVO> page) {
        return page.list().stream().map(QueryVOs.ChatVO::username)
                .filter(u -> u.startsWith(P)).toList();
    }

    /** 用户名 → 行。同一会话可能出现在多个账号名下（各有会话行），取遇到的第一行。 */
    private static Map<String, QueryVOs.ChatVO> byChat(List<QueryVOs.ChatVO> rows) {
        return rows.stream().collect(Collectors.toMap(QueryVOs.ChatVO::username, Function.identity(), (a, b) -> a));
    }

    /** 直写一行消息（dedup_key 带独占前缀），返回 id；time 为 null 即无时间行。 */
    private long insert(String key, String chat, String sender, String type, String body, OffsetDateTime time) {
        return jdbcTemplate.query(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO wx_message (dedup_key, chat_username, "
                    + "is_group, sender_username, type_code, create_time, create_time_raw, body) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id");
            ps.setString(1, KEY_PREFIX + key);
            ps.setString(2, chat);
            ps.setBoolean(3, chat.endsWith("@chatroom"));
            ps.setString(4, sender);
            ps.setString(5, type);
            if (time == null) {
                ps.setNull(6, Types.TIMESTAMP_WITH_TIMEZONE);
                ps.setNull(7, Types.BIGINT);
            } else {
                ps.setTimestamp(6, Timestamp.from(time.toInstant()));
                ps.setLong(7, time.toEpochSecond());
            }
            ps.setString(8, body);
            return ps;
        }, rs -> {
            rs.next();
            return rs.getLong(1);
        });
    }

    private void source(String account, String chat, long messageId, long localId) {
        jdbcTemplate.update("INSERT INTO wx_message_source_rel (account, chat_username, shard, local_id, message_id) "
                + "VALUES (?, ?, ?, ?, ?)", account, chat, P + "shard", localId, messageId);
    }

    /** 直写一行在册会话（is_deleted = 0），返回 id。 */
    private long conversation(String account, String username, OffsetDateTime lastMessageAt) {
        return jdbcTemplate.query(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO wx_conversation (account, username, is_group, "
                    + "display_name, last_message_at, message_count, unread) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id");
            ps.setString(1, account);
            ps.setString(2, username);
            ps.setBoolean(3, username.endsWith("@chatroom"));
            ps.setString(4, null);
            ps.setTimestamp(5, lastMessageAt == null ? null : Timestamp.from(lastMessageAt.toInstant()));
            ps.setLong(6, 0L);
            ps.setInt(7, 0);
            return ps;
        }, rs -> {
            rs.next();
            return rs.getLong(1);
        });
    }

    private static int index(List<QueryVOs.ChatVO> rows, String username) {
        for (int i = 0; i < rows.size(); i++) {
            if (username.equals(rows.get(i).username())) {
                return i;
            }
        }
        throw new AssertionError("会话不在首页: " + username);
    }
}
