package com.wechat.sync.server.query.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wechat.sync.server.common.PageVO;
import com.wechat.sync.server.message.entity.WxIngestBatchLogEntity;
import com.wechat.sync.server.message.entity.WxMessageAttachmentEntity;
import com.wechat.sync.server.message.entity.WxMessageSourceRelEntity;
import com.wechat.sync.server.message.mapper.WxIngestBatchLogMapper;
import com.wechat.sync.server.message.mapper.WxMessageAttachmentMapper;
import com.wechat.sync.server.message.mapper.WxMessageSourceRelMapper;
import com.wechat.sync.server.query.dto.CursorPageVO;
import com.wechat.sync.server.query.dto.QueryVOs;
import com.wechat.sync.server.query.dto.SearchRequest;
import com.wechat.sync.server.query.mapper.WxMessageQueryMapper;
import com.wechat.sync.server.relation.entity.WxContactEntity;
import com.wechat.sync.server.relation.entity.WxGroupMemberRelEntity;
import com.wechat.sync.server.relation.mapper.WxContactMapper;
import com.wechat.sync.server.relation.mapper.WxGroupMemberRelMapper;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiError;
import fun.commons.framework4j.web.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 查询服务（API_DESIGN §5，角色 admin）：chats / messages(keyset) / search / message detail /
 * contacts / group members / attachment / statistics dedup / ingest-batches。
 *
 * <p>账号清单与账号详情（§5.1/§5.2）是 {@code account.list} / {@code account.get}
 * （走 {@code AccountService}），不归本类。
 *
 * <p>分页双模式（§2.4 矩阵）：messages + search 走 keyset Cursor（{@link CursorCodec}）；
 * 其余管理类小表走 Offset（复用 {@link PageVO#clamp}），且 <b>禁深 offset</b>——
 * 请求 page &gt; 1000 直接 10102（PG OFFSET 1e5 行以上的翻页是逐行丢弃的顺序扫描，
 * 管理类小表没有翻那么深的正当场景，宁显式拒绝也不给慢查询开口子）。
 */
@Service
@RequiredArgsConstructor
public class QueryService {

    /** IN 列表分块上限（批量查 sources 按 message_id 切块，避免 SQL 过长） */
    private static final int CHUNK = 500;
    /** Offset 模式允许的最大页码（超过即 10102，禁深 offset） */
    private static final long MAX_OFFSET_PAGE = 1000;
    /** 时间入参按秒解析的位数上限（≤10 位按 epoch 秒，>10 位按 epoch 毫秒） */
    private static final int EPOCH_SECONDS_DIGITS = 11;

    private final WxMessageQueryMapper messageQueryMapper;
    private final WxMessageSourceRelMapper sourceRelMapper;
    private final WxMessageAttachmentMapper attachmentMapper;
    private final WxContactMapper contactMapper;
    private final WxGroupMemberRelMapper groupMemberRelMapper;
    private final WxIngestBatchLogMapper batchLogMapper;
    private final ObjectMapper objectMapper;

    // ------------------------------------------------------------- §5.2 chats

    /**
     * 会话列表：在册会话行 ∪ 没有会话行的会话（由消息聚合），合成一个按「最近一条在前」排好序的列表
     * （合并规则见 {@link WxMessageQueryMapper#pageChats}）。
     *
     * <p>早期是「会话表为空才整体切到聚合兜底」：只要库里有任意一个账号上报过会话，其它不上报会话层的
     * 账号（C++ 版 wxbot-helper）那些有消息的会话就全都从列表里消失。现在两种来源按会话逐个合并。
     * 按 {@code keyword} 找会话的重载见 {@link #chats(String, Boolean, String, long, long)}。
     */
    public PageVO<QueryVOs.ChatVO> chats(String account, Boolean isGroup, long page, long pageSize) {
        return chats(account, isGroup, null, page, pageSize);
    }

    /**
     * 会话列表，可按 {@code keyword} 找会话（v1.2.0）：用户名 / 昵称 / 备注 / 微信号 / 群名 / 会话显示名任一含关键字
     * （不分大小写，与 {@code contact.list} 的 keyword 同口径、同上限）。管理台订阅表单的「选择会话」靠它在全部
     * 会话里按名字找，不用把几千个会话全拉到浏览器里再筛。通配符由这里转义，关键字不当模式解释。
     */
    public PageVO<QueryVOs.ChatVO> chats(String account, Boolean isGroup, String keyword, long page, long pageSize) {
        PageVO.PageParams params = offsetParams(page, pageSize);
        String kw = checkKeyword(keyword);
        String pattern = kw == null ? null : "%" + escapeLike(kw) + "%";
        List<WxMessageQueryMapper.ChatListRow> rows = messageQueryMapper.pageChats(account, isGroup, pattern,
                params.pageSize(), (params.page() - 1) * params.pageSize());
        // 当页每一行都带着同一个总数（窗口计数）；页内无行时另数一次——首页就为空时它就是 0，
        // 翻过了末页时也让调用方拿到真实的 total 而不是 0
        long total = rows.isEmpty() ? messageQueryMapper.countChats(account, isGroup, pattern) : rows.get(0).getTotal();
        List<QueryVOs.ChatVO> list = rows.stream().map(QueryVOs.ChatVO::from).toList();
        return PageVO.of(attachLast(list), total, params.page(), params.pageSize());
    }

    /** 当页每个「账号 + 会话」回填该账号最新一条消息；一次批量 LATERAL，不在同名账号间串摘要。 */
    private List<QueryVOs.ChatVO> attachLast(List<QueryVOs.ChatVO> list) {
        if (list.isEmpty()) {
            return list;
        }
        Map<String, WxMessageQueryMapper.ChatLastRow> last = new HashMap<>();
        List<WxMessageQueryMapper.ChatScope> scopes = list.stream()
                .map(c -> new WxMessageQueryMapper.ChatScope(c.account(), c.username())).toList();
        for (WxMessageQueryMapper.ChatLastRow r : messageQueryMapper.lastMessagesByChats(scopes)) {
            last.putIfAbsent(chatKey(r.getAccount(), r.getChatUsername()), r);
        }
        return list.stream().map(c -> c.withLast(last.get(chatKey(c.account(), c.username())))).toList();
    }

    private static String chatKey(String account, String username) {
        return (account == null ? "" : account) + "\0" + username;
    }

    // ------------------------------------------------------- §5.3 / §5.5 messages

    /** 消息流：keyset 倒序 (create_time, id)；chat_username 必填且必须存在（首屏判，§7 → 10400）。 */
    public CursorPageVO<QueryVOs.MessageVO> messages(String chatUsername, String createTimeAfter,
                                                     String createTimeBefore, String senderUsername,
                                                     String typeName, String cursor, Integer limit) {
        return messages(chatUsername, null, createTimeAfter, createTimeBefore, senderUsername, typeName, cursor, limit);
    }

    /** 消息流加可选来源账号：只返回该内部账号上报过的消息；空白账号等同不过滤。 */
    public CursorPageVO<QueryVOs.MessageVO> messages(String chatUsername, String account, String createTimeAfter,
                                                     String createTimeBefore, String senderUsername,
                                                     String typeName, String cursor, Integer limit) {
        String chat = requireChatUsername(chatUsername);
        String accountFilter = trimToNull(account);
        CursorCodec.Key key = decodeCursor(cursor);
        // 存在性只判首屏（带 cursor 时该 chat 已在上一页出现过，不必再花一次 count）；
        // 指定账号时，会话本身有其它账号的消息也不能算存在
        if (key == null) {
            long count = accountFilter == null ? messageQueryMapper.countByChat(chat)
                    : messageQueryMapper.countByChatAndAccount(chat, accountFilter);
            if (count == 0) {
                throw notFound("chat_username 不存在: " + chat);
            }
        }
        int size = cursorLimit(limit);
        List<WxMessageQueryMapper.MessageRow> rows = messageQueryMapper.pageMessages(chat,
                trimToNull(senderUsername), trimToNull(typeName), accountFilter, null,
                parseTime(createTimeAfter, "create_time_after"),
                parseTime(createTimeBefore, "create_time_before"),
                key == null ? null : key.createTime(), key == null ? null : key.id(),
                size + 1);
        return toCursorPage(rows, size);
    }

    /**
     * 检索：q → {@code body ILIKE}。<b>规范禁左模糊，检索接口经评审豁免：内容检索业务必需</b>
     * （用户记不起原文前缀；通配符由服务层转义，%q% 是唯一豁免点）。chat_username 在这里是
     * 过滤语义（可空），不触发 §7 的 10400 存在性校验；其余条件全可空，keyset 兜底防深翻页。
     */
    public CursorPageVO<QueryVOs.MessageVO> search(SearchRequest request) {
        SearchRequest req = request == null ? emptySearch() : request;
        String q = req.normalize(req.q());
        CursorCodec.Key key = decodeCursor(req.cursor());
        int size = cursorLimit(req.limit());
        List<WxMessageQueryMapper.MessageRow> rows = messageQueryMapper.pageMessages(
                req.normalize(req.chatUsername()), req.normalize(req.senderUsername()),
                req.normalize(req.typeName()), req.normalize(req.account()),
                q == null ? null : "%" + escapeLike(q) + "%",
                parseTime(req.createTimeAfter(), "create_time_after"),
                parseTime(req.createTimeBefore(), "create_time_before"),
                key == null ? null : key.createTime(), key == null ? null : key.id(),
                size + 1);
        return toCursorPage(rows, size);
    }

    // ------------------------------------------------------------- §5.4 detail

    /** 单条详情：全文（content_raw）+ sources 全量 + attachments 全量；不存在 → 10400。 */
    public QueryVOs.MessageVO messageDetail(String messageId) {
        long id = parseId(messageId, "message_id");
        WxMessageQueryMapper.MessageRow row = messageQueryMapper.selectDetail(id);
        if (row == null) {
            throw notFound("消息不存在: " + messageId);
        }
        List<Long> ids = List.of(id);
        Map<Long, List<QueryVOs.MessageVO.SourceVO>> sources = loadSources(ids); // 单 id，同一条分块路径
        List<QueryVOs.AttachmentVO> attachments = attachmentMapper.selectList(
                        new LambdaQueryWrapper<WxMessageAttachmentEntity>()
                                .eq(WxMessageAttachmentEntity::getMessageId, id)
                                .orderByAsc(WxMessageAttachmentEntity::getKind)
                                .orderByAsc(WxMessageAttachmentEntity::getTier))
                .stream().map(QueryVOs.AttachmentVO::from).toList();
        return QueryVOs.MessageVO.fromDetail(row, sources.getOrDefault(id, List.of()), attachments);
    }

    // ------------------------------------------------------------- §5.6 contacts

    public PageVO<QueryVOs.ContactVO> contacts(String account, String username, long page, long pageSize) {
        return contacts(account, username, null, page, pageSize);
    }

    /** 关键字上限：模糊匹配走不了索引（ILIKE '%kw%'），不给超长入参扫全表的机会。 */
    private static final int CONTACT_KEYWORD_MAX = 64;
    /** {@code usernames} 批量精确匹配一次最多带多少个用户名（同 {@link PageVO#MAX_PAGE_SIZE}：一页要解析的也就这么多行）。 */
    static final int CONTACT_USERNAMES_MAX = 200;
    /** 单个用户名的位数上限（{@code wx_contact.username} 的列宽；超了本来也匹配不上，直接 10102）。 */
    static final int CONTACT_USERNAME_MAX = 64;

    /** keyword 裁剪 + 长度校验（超长 → 10102 field=keyword）；空白 = 不过滤。 */
    private String checkKeyword(String keyword) {
        String kw = trimToNull(keyword);
        if (kw != null && kw.length() > CONTACT_KEYWORD_MAX) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, "keyword 最多 " + CONTACT_KEYWORD_MAX + " 个字符",
                    List.of(ApiError.of("keyword", "FORMAT_INVALID",
                            "keyword 最多 " + CONTACT_KEYWORD_MAX + " 个字符", kw.length())));
        }
        return kw;
    }

    /**
     * 联系人（Offset）。{@code keyword} 非空时按 用户名 / 别名 / 昵称 / 备注 模糊匹配（不分大小写）——管理台通讯录的
     * 搜索框用：只在当前页里筛的话，翻页之外的联系人永远搜不到。
     */
    public PageVO<QueryVOs.ContactVO> contacts(String account, String username, String keyword, long page, long pageSize) {
        String kw = checkKeyword(keyword);
        PageVO.PageParams params = offsetParams(page, pageSize);
        // 与 message.search 同口径：ILIKE 不分大小写，用户输入里的 % / _ 先转义、不当通配符解释
        String pattern = kw == null ? null : "%" + escapeLike(kw) + "%";
        Page<WxContactEntity> result = contactMapper.selectPage(
                Page.of(params.page(), params.pageSize()),
                new LambdaQueryWrapper<WxContactEntity>()
                        .eq(account != null, WxContactEntity::getAccount, account)
                        .eq(username != null, WxContactEntity::getUsername, username)
                        .eq(WxContactEntity::getIsDeleted, 0)
                        .and(kw != null, w -> keywordMatch(w, pattern))
                        .orderByDesc(WxContactEntity::getId));
        return PageVO.map(result.getRecords(), result.getTotal(), params.page(), params.pageSize(),
                QueryVOs.ContactVO::from);
    }

    /** keyword 的四列 OR 模糊匹配（用户名 / 别名 / 昵称 / 备注，ILIKE 不分大小写；通配符已转义）。 */
    private static void keywordMatch(LambdaQueryWrapper<WxContactEntity> w, String pattern) {
        w.apply("username ILIKE {0}", pattern)
                .or().apply("alias ILIKE {0}", pattern)
                .or().apply("nick_name ILIKE {0}", pattern)
                .or().apply("remark ILIKE {0}", pattern);
    }

    /**
     * 联系人（Offset），多一个可选的 {@code usernames}：按用户名批量精确匹配，每个用户名至多回一行。管理台的聊天页拿它
     * 把一页会话 / 一屏群成员的显示名一次解析完——原先一个用户名发一次请求，一页 50 个会话就是四五十次
     * {@code contact.list}，而 WebSocket 上所有管理台会话共用每类每分钟 120 次的额度，连翻两页就超了。
     * 不带 {@code usernames} 时与原接口逐位相同。
     */
    public PageVO<QueryVOs.ContactVO> contacts(String account, String username, List<String> usernames, String keyword,
                                               long page, long pageSize) {
        List<String> batch = normalizeUsernames(usernames);
        return batch == null
                ? contacts(account, username, keyword, page, pageSize)
                : contactsByUsernames(account, username, batch, keyword, offsetParams(page, pageSize));
    }

    /**
     * {@code usernames} 归一：缺失 → null（不走批量口径）；空白元素丢掉，其余裁剪后按出现顺序去重。
     * 超过 {@link #CONTACT_USERNAMES_MAX} 个、或单个超过 {@link #CONTACT_USERNAME_MAX} 位 → 10102 field=usernames，不碰库。
     */
    private List<String> normalizeUsernames(List<String> usernames) {
        if (usernames == null) {
            return null;
        }
        if (usernames.size() > CONTACT_USERNAMES_MAX) {
            throw invalidUsernames("usernames 一次最多 " + CONTACT_USERNAMES_MAX + " 个", usernames.size());
        }
        List<String> out = new ArrayList<>();
        for (String raw : usernames) {
            String one = trimToNull(raw);
            if (one == null) {
                continue;
            }
            if (one.length() > CONTACT_USERNAME_MAX) {
                throw invalidUsernames("usernames 里的用户名最多 " + CONTACT_USERNAME_MAX + " 位", one.length());
            }
            if (!out.contains(one)) {
                out.add(one);
            }
        }
        return out;
    }

    private static ApiException invalidUsernames(String message, Object value) {
        return new ApiException(ApiCode.PARAM_FORMAT_ERROR, message,
                List.of(ApiError.of("usernames", "FORMAT_INVALID", message, value)));
    }

    /**
     * 批量精确匹配：一次 IN 查询取回这些用户名的在册行，每个用户名只留一行——同一用户名在多个账号下各有一行时
     * （{@code (account, username)} 唯一），优先留带名字的（备注或昵称非空），其次 id 最大（最近入库的那行）；
     * 指定了 {@code account} 就只在该账号里找。回执顺序跟着入参走，没查到的用户名不出行；
     * {@code total} 是去重后的个数，分页也作用在这份清单上。
     */
    private PageVO<QueryVOs.ContactVO> contactsByUsernames(String account, String username, List<String> usernames,
                                                           String keyword, PageVO.PageParams params) {
        String kw = checkKeyword(keyword);
        Map<String, WxContactEntity> found = new HashMap<>();
        if (!usernames.isEmpty()) {
            String pattern = kw == null ? null : "%" + escapeLike(kw) + "%";
            List<WxContactEntity> rows = contactMapper.selectList(new LambdaQueryWrapper<WxContactEntity>()
                    .eq(account != null, WxContactEntity::getAccount, account)
                    .eq(username != null, WxContactEntity::getUsername, username)
                    .in(WxContactEntity::getUsername, usernames)
                    .eq(WxContactEntity::getIsDeleted, 0)
                    .and(kw != null, w -> keywordMatch(w, pattern))
                    .orderByDesc(WxContactEntity::getId));
            for (WxContactEntity row : rows) {
                WxContactEntity kept = found.get(row.getUsername());
                if (kept == null || (hasName(row) && !hasName(kept))) {
                    found.put(row.getUsername(), row);
                }
            }
        }
        List<QueryVOs.ContactVO> all = new ArrayList<>();
        for (String one : usernames) {
            WxContactEntity row = found.get(one);
            if (row != null) {
                all.add(QueryVOs.ContactVO.from(row));
            }
        }
        long from = Math.min((params.page() - 1) * params.pageSize(), all.size());
        long to = Math.min(from + params.pageSize(), all.size());
        return PageVO.of(all.subList((int) from, (int) to), all.size(), params.page(), params.pageSize());
    }

    private static boolean hasName(WxContactEntity row) {
        return (row.getRemark() != null && !row.getRemark().isBlank())
                || (row.getNickName() != null && !row.getNickName().isBlank());
    }

    // ------------------------------------------------------- §5.7 group members

    /** union=true 走视图 v_wx_group_members_union（跨账号并集 + seen_in_accounts）；否则查本账号成员行。 */
    public PageVO<QueryVOs.GroupMemberVO> groupMembers(String groupUsername, String account, boolean union,
                                                       long page, long pageSize) {
        String group = requireParam(groupUsername, "group_username");
        PageVO.PageParams params = offsetParams(page, pageSize);
        if (union) {
            Page<WxMessageQueryMapper.UnionMemberRow> p = Page.of(params.page(), params.pageSize());
            List<WxMessageQueryMapper.UnionMemberRow> rows =
                    messageQueryMapper.pageUnionMembers(p, group);
            return PageVO.map(rows, p.getTotal(), params.page(), params.pageSize(),
                    QueryVOs.GroupMemberVO::fromUnion);
        }
        Page<WxGroupMemberRelEntity> result = groupMemberRelMapper.selectPage(
                Page.of(params.page(), params.pageSize()),
                new LambdaQueryWrapper<WxGroupMemberRelEntity>()
                        .eq(WxGroupMemberRelEntity::getGroupUsername, group)
                        .eq(account != null, WxGroupMemberRelEntity::getAccount, account)
                        .orderByAsc(WxGroupMemberRelEntity::getMemberUsername));
        return PageVO.map(result.getRecords(), result.getTotal(), params.page(), params.pageSize(),
                QueryVOs.GroupMemberVO::from);
    }

    // ------------------------------------------------------- §5.3 #49 每日入库量

    /** 趋势图缺省看多少天；上限（再长的按月看，这里不做）。 */
    static final int DAILY_DAYS_DEFAULT = 14;
    static final int DAILY_DAYS_MAX = 90;
    /** 时区偏移的合法范围（±14 小时）。 */
    static final int DAILY_OFFSET_LIMIT_MINUTES = 14 * 60;

    /**
     * 近 N 天每天的入库量（概览页的趋势图）。按管理台所在时区切天：{@code tzOffsetMinutes} 是相对 UTC 的分钟数
     * （浏览器里 {@code -new Date().getTimezoneOffset()}），不给就用服务端所在时区。没上报批次的日子也出一行（各项为 0），
     * 返回恰好 N 天、升序、最后一天是「今天」。
     */
    public QueryVOs.DailyIngestVO dailyIngest(Integer days, Integer tzOffsetMinutes) {
        int n = days == null ? DAILY_DAYS_DEFAULT : days;
        if (n < 1 || n > DAILY_DAYS_MAX) {
            String message = "days 必须在 1~" + DAILY_DAYS_MAX;
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, message,
                    List.of(ApiError.of("days", "FORMAT_INVALID", message, days)));
        }
        int offset = tzOffsetMinutes == null
                ? ZoneId.systemDefault().getRules().getOffset(Instant.now()).getTotalSeconds() / 60 : tzOffsetMinutes;
        if (offset < -DAILY_OFFSET_LIMIT_MINUTES || offset > DAILY_OFFSET_LIMIT_MINUTES) {
            String message = "tz_offset_minutes 必须在 -" + DAILY_OFFSET_LIMIT_MINUTES + "~" + DAILY_OFFSET_LIMIT_MINUTES;
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, message,
                    List.of(ApiError.of("tz_offset_minutes", "FORMAT_INVALID", message, tzOffsetMinutes)));
        }
        ZoneOffset zone = ZoneOffset.ofTotalSeconds(offset * 60);
        LocalDate today = LocalDate.now(zone);
        OffsetDateTime until = today.plusDays(1).atStartOfDay(zone).toOffsetDateTime();
        Map<LocalDate, WxMessageQueryMapper.DailyIngestRow> byDay = new HashMap<>();
        for (WxMessageQueryMapper.DailyIngestRow row : messageQueryMapper
                .dailyIngest(until.minusDays(n), until, zoneId(offset))) {
            byDay.put(row.getDay(), row);
        }
        List<QueryVOs.DailyIngestVO.Day> list = new ArrayList<>(n);
        for (LocalDate d = today.minusDays(n - 1L); !d.isAfter(today); d = d.plusDays(1)) {
            WxMessageQueryMapper.DailyIngestRow row = byDay.get(d);
            list.add(new QueryVOs.DailyIngestVO.Day(d.toString(), row == null ? 0 : row.getBatches().intValue(),
                    row == null ? 0 : row.getFailed().intValue(), row == null ? 0 : row.getMessages().intValue(),
                    row == null ? 0 : row.getInserted().intValue()));
        }
        return new QueryVOs.DailyIngestVO(n, zoneId(offset), list);
    }

    /** UTC 偏移写成 ±hh:mm（ISO 约定，东为正；映射层按 interval 交给 PostgreSQL 切天，回执里的 timezone 也是它）。 */
    private static String zoneId(int offsetMinutes) {
        return String.format("%+03d:%02d", offsetMinutes / 60, Math.abs(offsetMinutes % 60));
    }

    // ---------------------------------------------------------- §5.8 attachment

    public QueryVOs.AttachmentVO attachment(String attachmentId) {
        long id = parseId(attachmentId, "attachment_id");
        var entity = attachmentMapper.selectById(id);
        if (entity == null) {
            throw notFound("附件不存在: " + attachmentId);
        }
        return QueryVOs.AttachmentVO.from(entity);
    }

    // ------------------------------------------------------- §5.10 statistics

    /** 去重视图分页：source_accounts 由视图聚合，accounts 经 to_json 还原成列表。 */
    public PageVO<QueryVOs.DedupVO> dedupStatistics(String chatUsername, long page, long pageSize) {
        PageVO.PageParams params = offsetParams(page, pageSize);
        Page<WxMessageQueryMapper.DedupRow> p = Page.of(params.page(), params.pageSize());
        List<WxMessageQueryMapper.DedupRow> rows = messageQueryMapper.pageDedup(p, trimToNull(chatUsername));
        List<QueryVOs.DedupVO> list = rows.stream().map(r -> new QueryVOs.DedupVO(String.valueOf(r.getId()),
                r.getChatUsername(), r.getServerId() == null ? null : String.valueOf(r.getServerId()),
                r.getDedupKey(), r.getSenderUsername(), r.getCreateTime(), r.getTypeName(),
                r.getSourceAccounts(), parseAccounts(r.getAccountsJson()))).toList();
        return PageVO.of(list, p.getTotal(), params.page(), params.pageSize());
    }

    // ---------------------------------------------------- §5.11 ingest-batches

    /** 最近上报批次（倒序）。显式列清单并排除 error 文本大字段（DB_DESIGN §12.2）。 */
    public PageVO<QueryVOs.IngestBatchVO> ingestBatches(String account, long page, long pageSize) {
        PageVO.PageParams params = offsetParams(page, pageSize);
        Page<WxIngestBatchLogEntity> result = batchLogMapper.selectPage(
                Page.of(params.page(), params.pageSize()),
                new LambdaQueryWrapper<WxIngestBatchLogEntity>()
                        .eq(account != null, WxIngestBatchLogEntity::getAccount, account)
                        .select(WxIngestBatchLogEntity::getId, WxIngestBatchLogEntity::getAccount,
                                WxIngestBatchLogEntity::getBatchRef, WxIngestBatchLogEntity::getStartedAt,
                                WxIngestBatchLogEntity::getDurationMs, WxIngestBatchLogEntity::getNMessages,
                                WxIngestBatchLogEntity::getNSources, WxIngestBatchLogEntity::getNInserted,
                                WxIngestBatchLogEntity::getNMerged, WxIngestBatchLogEntity::getStatus,
                                WxIngestBatchLogEntity::getCreatedAt)
                        .orderByDesc(WxIngestBatchLogEntity::getStartedAt)
                        .orderByDesc(WxIngestBatchLogEntity::getId));
        return PageVO.map(result.getRecords(), result.getTotal(), params.page(), params.pageSize(),
                QueryVOs.IngestBatchVO::from);
    }

    // ============================================================== 私有工具

    /** 裁剪 + 组装 sources 摘要 + 推导 next_cursor。 */
    private CursorPageVO<QueryVOs.MessageVO> toCursorPage(List<WxMessageQueryMapper.MessageRow> fetched,
                                                          int limit) {
        boolean hasMore = fetched.size() > limit;
        List<WxMessageQueryMapper.MessageRow> page = hasMore ? fetched.subList(0, limit) : fetched;
        Map<Long, List<QueryVOs.MessageVO.SourceVO>> sources =
                loadSources(page.stream().map(WxMessageQueryMapper.MessageRow::getId).toList());
        List<QueryVOs.MessageVO> list = page.stream()
                .map(row -> QueryVOs.MessageVO.fromRow(row, sources.getOrDefault(row.getId(), List.of())))
                .toList();
        String nextCursor = null;
        if (hasMore && !page.isEmpty()) {
            WxMessageQueryMapper.MessageRow last = page.get(page.size() - 1);
            nextCursor = CursorCodec.encode(epochMillis(last.getCreateTime()), last.getId());
        }
        return new CursorPageVO<>(list, nextCursor, hasMore);
    }

    /** 按 message_id 批量查来源行（IN 分块 ≤500）聚合成 sources 摘要。 */
    private Map<Long, List<QueryVOs.MessageVO.SourceVO>> loadSources(List<Long> messageIds) {
        Map<Long, List<QueryVOs.MessageVO.SourceVO>> out = new HashMap<>();
        for (int i = 0; i < messageIds.size(); i += CHUNK) {
            List<Long> chunk = messageIds.subList(i, Math.min(i + CHUNK, messageIds.size()));
            for (WxMessageSourceRelEntity e : sourceRelMapper.selectList(
                    new LambdaQueryWrapper<WxMessageSourceRelEntity>()
                            .in(WxMessageSourceRelEntity::getMessageId, chunk)
                            .orderByAsc(WxMessageSourceRelEntity::getAccount)
                            .orderByAsc(WxMessageSourceRelEntity::getShard)
                            .orderByAsc(WxMessageSourceRelEntity::getLocalId))) {
                out.computeIfAbsent(e.getMessageId(), k -> new ArrayList<>())
                        .add(new QueryVOs.MessageVO.SourceVO(e.getAccount(), e.getShard(), e.getLocalId()));
            }
        }
        return out;
    }

    /** Offset 模式统一入口：先禁深 offset（>1000 → 10102），再走既有钳制（page≥1 / size≤200）。 */
    private PageVO.PageParams offsetParams(long page, long pageSize) {
        if (page > MAX_OFFSET_PAGE) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR,
                    "page 超过上限 " + MAX_OFFSET_PAGE + "（禁深 offset，请缩小筛选范围）",
                    List.of(ApiError.of("page", "FORMAT_INVALID",
                            "page 必须在 1~" + MAX_OFFSET_PAGE, page)));
        }
        return PageVO.clamp(page, pageSize);
    }

    /** Cursor 模式页大小钳制：缺省 20，夹在 [1, 200]（与 PageVO.MAX_PAGE_SIZE 同口径）。 */
    private int cursorLimit(Integer limit) {
        long raw = limit == null ? PageVO.DEFAULT_PAGE_SIZE : limit;
        return (int) Math.min(Math.max(raw, 1), PageVO.MAX_PAGE_SIZE);
    }

    private CursorCodec.Key decodeCursor(String cursor) {
        return cursor == null || cursor.isBlank() ? null : CursorCodec.decode(cursor);
    }

    private String requireChatUsername(String chatUsername) {
        return requireParam(chatUsername, "chat_username");
    }

    private String requireParam(String value, String field) {
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            throw new ApiException(ApiCode.PARAM_MISSING, field + " 必填",
                    List.of(ApiError.of(field, "PARAM_MISSING", field + " 必填", null)));
        }
        return trimmed;
    }

    /** 时间入参解析：ISO-8601 / Instant / epoch 秒 / epoch 毫秒；非法 → 10102（field 指到参数）。 */
    private OffsetDateTime parseTime(String raw, String field) {
        String value = trimToNull(raw);
        if (value == null) {
            return null;
        }
        try {
            if (value.chars().allMatch(Character::isDigit)) {
                Instant instant = value.length() < EPOCH_SECONDS_DIGITS
                        ? Instant.ofEpochSecond(Long.parseLong(value))
                        : Instant.ofEpochMilli(Long.parseLong(value));
                return OffsetDateTime.ofInstant(instant, java.time.ZoneOffset.UTC);
            }
            return OffsetDateTime.parse(value);
        } catch (RuntimeException e) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, field + " 时间格式非法: " + value,
                    List.of(ApiError.of(field, "FORMAT_INVALID",
                            "支持 ISO-8601 / epoch 秒 / epoch 毫秒", value)));
        }
    }

    /** 路径变量 id 解析：非数字 → 10102（防把脏输入直接打到 bigint 绑定上）。 */
    private long parseId(String raw, String field) {
        String value = trimToNull(raw);
        if (value != null && value.chars().allMatch(Character::isDigit)) {
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                // 超过 bigint 范围，走下面的 10102
            }
        }
        throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, field + " 必须是数字 id: " + raw,
                List.of(ApiError.of(field, "FORMAT_INVALID", "必须是十进制数字 id", raw)));
    }

    /** ILIKE 通配符转义（PG 缺省转义符是反斜杠），用户输入不当作模式解释。 */
    private String escapeLike(String q) {
        return q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /** v_wx_message_dedup.accounts 的 JSON 形态 → 列表（to_json 输出恒为合法 JSON 数组）。 */
    private List<String> parseAccounts(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {
            });
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            return List.of();
        }
    }

    private SearchRequest emptySearch() {
        return new SearchRequest(null, null, null, null, null, null, null, null, null);
    }

    private long epochMillis(OffsetDateTime time) {
        return time == null ? 0L : time.toInstant().toEpochMilli();
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private ApiException notFound(String message) {
        return new ApiException(ApiCode.NOT_FOUND, message);
    }
}
