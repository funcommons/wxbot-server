package com.wechat.sync.server.query.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import lombok.Data;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;

/**
 * 查询侧专用 Mapper（只读，T6 新增；不复用 T4 的 ingest Mapper——那边的实体带 content_raw
 * 等大字段，{@code BaseMapper} 会按实体列清单全取，违反 DB_DESIGN §12.2 大字段纪律）。
 *
 * <p>纪律（DB_DESIGN §12）：① 全部显式列清单，<strong>绝不 SELECT *</strong>；消息列表/检索
 * <strong>不取 content_raw</strong>（详情单查才取）；② LIMIT 由服务层钳到 ≤200（规范上限 1000）；
 * ③ keyset 谓词 {@code (create_time, id) < (?, ?)} 走 idx_wx_message_chat_time 前缀。
 */
public interface WxMessageQueryMapper {

    /** 列表/检索共用的行载体（@Data 而非 record：MyBatis 自动映射走 setter，最稳）。 */
    @Data
    class MessageRow {
        private Long id;
        private String chatUsername;
        private Boolean isGroup;
        private Long serverId;
        private String serverIdRaw;
        private String senderUsername;
        private String senderSource;
        private String typeCode;
        private String typeName;
        private OffsetDateTime createTime;
        private Long createTimeRaw;
        private String body;
        private String contentSha256;
        private Boolean isRevoked;
        private OffsetDateTime revokedAt;
        private Integer seenAccounts;
        private OffsetDateTime createdAt;
        private OffsetDateTime lastSeenAt;
        /** 仅详情查询取（大字段）；列表/检索恒 null */
        private String contentRaw;
        /** 仅详情查询取；列表恒 null */
        private String dedupKey;
    }

    /**
     * 消息流 / 检索共用 keyset 分页（API_DESIGN §5.3 / §5.5）：倒序 {@code (create_time, id)}，
     * 全部过滤条件可选（null = 不过滤）。{@code bodyPattern} 由服务层转义后拼好
     * {@code %q%}——<b>规范禁左模糊，检索接口经评审豁免：内容检索业务必需</b>（用户记不起原文前缀），
     * v1 用现有 btree 索引 + ILIKE，不建 trgm/tsvector（DB_DESIGN §14 同口径，接口不变可后升级）。
     * {@code account} 过滤走 EXISTS 子查询（一条消息 × N 来源，命中任一来源账号即算）。
     *
     * <p>cursor 位点拆成 cursorTime/cursorId 两个标量参数传（不传 record：MyBatis 参数属性访问
     * 只认 JavaBean 的 getX/isX，record 访问器不保证可用）。
     *
     * @param limit 已钳制（≤200），DB_DESIGN §12.1 的 LIMIT ≤ 1000 由此保证
     */
    @Select("""
            <script>
            SELECT m.id, m.chat_username, m.is_group, m.server_id, m.server_id_raw,
                   m.sender_username, m.sender_source, m.type_code, m.type_name,
                   m.create_time, m.create_time_raw, m.body, m.content_sha256,
                   m.is_revoked, m.revoked_at, m.seen_accounts, m.created_at, m.last_seen_at
              FROM wx_message m
             <where>
               <if test="chatUsername != null">AND m.chat_username = #{chatUsername}</if>
               <if test="senderUsername != null">AND m.sender_username = #{senderUsername}</if>
               <if test="typeName != null">AND m.type_name = #{typeName}</if>
               <if test="after != null">AND m.create_time &gt;= #{after}</if>
               <if test="before != null">AND m.create_time &lt; #{before}</if>
               <if test="account != null">
                 AND EXISTS (SELECT 1 FROM wx_message_source_rel sr
                              WHERE sr.message_id = m.id AND sr.account = #{account})
               </if>
               <if test="bodyPattern != null">AND m.body ILIKE #{bodyPattern}</if>
               <if test="cursorTime != null">AND (m.create_time, m.id) &lt; (#{cursorTime}, #{cursorId})</if>
             </where>
             ORDER BY m.create_time DESC, m.id DESC
             LIMIT #{limit}
            </script>
            """)
    List<MessageRow> pageMessages(@Param("chatUsername") String chatUsername,
                                  @Param("senderUsername") String senderUsername,
                                  @Param("typeName") String typeName,
                                  @Param("account") String account,
                                  @Param("bodyPattern") String bodyPattern,
                                  @Param("after") OffsetDateTime after,
                                  @Param("before") OffsetDateTime before,
                                  @Param("cursorTime") OffsetDateTime cursorTime,
                                  @Param("cursorId") Long cursorId,
                                  @Param("limit") int limit);

    /**
     * 单条详情（API_DESIGN §5.4）：唯一取 content_raw / dedup_key 全文的入口（大字段按需取）。
     */
    @Select("""
            SELECT m.id, m.chat_username, m.is_group, m.server_id, m.server_id_raw,
                   m.sender_username, m.sender_source, m.type_code, m.type_name,
                   m.create_time, m.create_time_raw, m.body, m.content_raw, m.content_sha256,
                   m.dedup_key, m.is_revoked, m.revoked_at, m.seen_accounts,
                   m.created_at, m.last_seen_at
              FROM wx_message m
             WHERE m.id = #{messageId}
            """)
    MessageRow selectDetail(@Param("messageId") long messageId);

    /**
     * <p>会话列表的「账号 × 会话」可见集——三个公共表表达式，{@link #pageChats} 与 {@link #countChats} 共用同一段，
     * 保证「翻页看到的」与「数出来的」是同一批：
     * <ul>
     *   <li>{@code kw}：名字里含关键字的会话用户名（只在带 {@code keyword} 时非空，见
     *       {@link #CHATS_KW_CTE}）；</li>
     *   <li>{@code cov}：在册的会话行（wx_conversation，客户端上报），按账号 / 类型过滤；</li>
     *   <li>{@code agg}：同步到的消息按「来源账号 + 会话」聚合（条数、最近一条的时间），同一套过滤。客户端不上报会话层
     *       （C++ 版 wxbot-helper）的账号，它的会话只能从这里来。</li>
     * </ul>
     * 入参为 null 即没有这一个过滤条件——用动态 SQL 拼分支，而不是「参数为空 或 等于参数」：
     * {@code EXISTS} 只有单独成一个 AND 分支，规划器才能把它转成半连接；夹在 {@code OR} 里会退化成
     * 逐行子计划 + 外部排序（20 万条消息的库上实测 240 ms 对 87 ms）。
     */
    String CHATS_KW_CTE = """
            kw AS MATERIALIZED (
                <choose>
                    <when test='keyword != null'>
                        SELECT username FROM wx_contact
                         WHERE is_deleted = 0
                           AND (username ILIKE #{keyword} OR nick_name ILIKE #{keyword}
                                OR remark ILIKE #{keyword} OR alias ILIKE #{keyword})
                        UNION
                        SELECT username FROM wx_group WHERE is_deleted = 0 AND display_name ILIKE #{keyword}
                        UNION
                        SELECT username FROM wx_conversation WHERE is_deleted = 0 AND display_name ILIKE #{keyword}
                    </when>
                    <otherwise>
                        SELECT NULL::varchar AS username WHERE false
                    </otherwise>
                </choose>
            )""";
    String CHATS_COV_CTE = """
            , cov AS MATERIALIZED (
                SELECT c.id, c.account, c.username, c.is_group, c.display_name,
                       c.last_message_at, c.message_count, c.unread, c.updated_at
                  FROM wx_conversation c
                 WHERE c.is_deleted = 0
                 <if test='account != null'>AND c.account = #{account}</if>
                 <if test='isGroup != null'>AND c.is_group = #{isGroup}</if>
                 <if test='keyword != null'>
                   AND (c.username ILIKE #{keyword} OR c.username IN (SELECT username FROM kw))
                 </if>
            )""";
    String CHATS_AGG_CTE = """
            , agg AS MATERIALIZED (
                SELECT <choose>
                           <when test='account != null'>#{account}::text</when>
                           <otherwise>ar.account</otherwise>
                       </choose> AS account,
                       m.chat_username AS username,
                       (m.chat_username LIKE '%@chatroom') AS is_group,
                       count(*) AS message_count,
                       max(m.create_time) AS last_message_at
                  FROM wx_message m
                 <if test='account == null'>
                   LEFT JOIN wx_message_source_rel ar ON ar.message_id = m.id
                 </if>
                 WHERE 1 = 1
                 <if test='isGroup != null'>AND (m.chat_username LIKE '%@chatroom') = #{isGroup}</if>
                 <if test='account != null'>
                   AND EXISTS (SELECT 1 FROM wx_message_source_rel sr
                                WHERE sr.message_id = m.id AND sr.account = #{account})
                 </if>
                 <if test='keyword != null'>
                   AND (m.chat_username ILIKE #{keyword} OR m.chat_username IN (SELECT username FROM kw))
                 </if>
                 GROUP BY <if test='account == null'>ar.account,</if> m.chat_username
            )""";

    /**
     * 会话列表的关键字过滤（v1.2.0，{@code chat.list} 的可选 {@code keyword}；订阅表单的「选择会话」用它按名字找会话）：
     * 会话用户名本身含关键字，或者这个会话在 {@code kw} 里——通讯录的用户名 / 昵称 / 备注 / 微信号、群的群名、
     * 会话行的显示名任一含关键字（不分大小写，通配符由服务层转义）。{@code kw} 先物化成一小组用户名，
     * {@code cov} / {@code agg} 里都是 {@code IN (SELECT username FROM kw)}：规划器把它做成哈希半连接，
     * 消息表那一遍扫描每行只多一次哈希查找，不是逐行去查通讯录。{@code kw} 不按账号过滤：一个会话在哪个账号下
     * 叫什么，都是它的名字。不带关键字时它是一张空表（物化后零行；后面的 {@code IN} 分支由 {@code <if>} 整个拿掉）。
     * 公共表表达式只能引用排在它前面的：{@code kw} 排在最前。
     */

    /**
     * 会话列表的一页：在册会话行 ∪ 没有会话行的会话（由消息聚合而成），合成一个列表后按「最近一条在前」排序。
     *
     * <p>合并规则（每个「账号 + 会话」恰好出现一次，不重复也不漏）：
     * <ul>
     *   <li>有会话行的账号出行本身（id / 账号 / 名称 / 未读数照旧），最近时间取
     *       <b>同账号会话行上报的与同账号消息里实际最新的二者较晚者</b>；</li>
     *   <li>某账号有消息、但没有它自己的会话行时合成一行：id 为空、账号是该来源账号。
     *       别的账号有同名会话行既不能吞掉这一行，也不能被当成它的归属；</li>
     *   <li>全部账号视图允许同名会话按账号各占一行，调用方必须用账号 + username 共同标识选择。</li>
     * </ul>
     *
     * <p>耗时与消息表行数成正比：每取一页都要把消息表扫一遍做聚合（排好序才能翻页），与原先「会话表为空才
     * 兜底」时的兜底路径同量级，只是现在有会话行时也要付这一遍。页内每行带同一个窗口计数 {@code total}。
     * 无时间的会话（NULL）排在最后。{@code limit} 已钳制（≤200）。
     */
    @Select("<script>WITH "
            + CHATS_KW_CTE
            + CHATS_COV_CTE
            + CHATS_AGG_CTE
            + """
            SELECT x.id, x.account, x.username, x.is_group, x.display_name, x.last_message_at,
                   x.message_count, x.unread, x.updated_at, count(*) OVER () AS total
              FROM (
                    SELECT c.id, c.account, c.username, c.is_group, c.display_name,
                           GREATEST(c.last_message_at, a.last_message_at) AS last_message_at,
                           c.message_count, c.unread, c.updated_at
                      FROM cov c
                      LEFT JOIN agg a ON a.username = c.username AND a.account = c.account
                    UNION ALL
                    SELECT NULL::bigint, a.account, a.username, a.is_group, NULL::varchar,
                           a.last_message_at, a.message_count, NULL::integer, a.last_message_at
                      FROM agg a
                     WHERE NOT EXISTS (SELECT 1 FROM cov c
                                        WHERE c.username = a.username AND c.account = a.account)
              ) x
             ORDER BY x.last_message_at DESC NULLS LAST, x.id DESC NULLS LAST, x.username, x.account
             LIMIT #{limit} OFFSET #{offset}
            </script>""")
    List<ChatListRow> pageChats(@Param("account") String account,
                                @Param("isGroup") Boolean isGroup,
                                @Param("keyword") String keyword,
                                @Param("limit") long limit,
                                @Param("offset") long offset);

    /** 会话总数：在册会话行 + 没有会话行的会话（与 {@link #pageChats} 同一段可见集、同一套过滤）。 */
    @Select("<script>WITH "
            + CHATS_KW_CTE
            + CHATS_COV_CTE
            + CHATS_AGG_CTE
            + """
            SELECT (SELECT count(*) FROM cov)
                 + (SELECT count(*) FROM agg a
                     WHERE NOT EXISTS (SELECT 1 FROM cov c
                                        WHERE c.username = a.username AND c.account = a.account))
            </script>""")
    long countChats(@Param("account") String account, @Param("isGroup") Boolean isGroup,
                    @Param("keyword") String keyword);

    /** 会话列表行（在册会话行与合成的聚合行同一形态；@Data：MyBatis setter 自动映射，同 MessageRow 约定）。 */
    @Data
    class ChatListRow {
        /** 在册会话行的 id；由消息聚合出来的行没有。 */
        private Long id;
        /** 会话行的账号；聚合行是过滤的账号，「全部账号」时为空。 */
        private String account;
        private String username;
        private Boolean isGroup;
        private String displayName;
        private OffsetDateTime lastMessageAt;
        private Long messageCount;
        private Integer unread;
        private OffsetDateTime updatedAt;
        /** 窗口计数：这一页每一行都带同一个总数。 */
        private Long total;
    }

    /** 会话页摘要查询的一个坐标；正常客户端上报的行有账号，无来源关系的旧数据用 null 保留全局只读行。 */
    @Data
    class ChatScope {
        private String account;
        private String username;

        public ChatScope(String account, String username) {
            this.account = account;
            this.username = username;
        }
    }

    /**
     * 会话页摘要（§5.2）：给定当页会话的用户名清单，各取最新一条消息。驱动表是入参清单（VALUES），
     * 每个会话一次 LATERAL：等值 {@code chat_username} 沿 {@code idx_wx_message_chat_time} 索引序取
     * 首行即停（LIMIT 1），代价与当页会话数成正比、与各会话消息总量无关——不能用 DISTINCT ON + IN，
     * 那要把这些会话的全部消息排序去重。
     *
     * <p>排序键刻意与索引同序（{@code create_time DESC, id DESC}，id 走 Incremental Sort）：
     * 一旦写成 {@code NULLS LAST} 就与 DESC 索引的天然序（NULL 在前）不符，规划器会退化成
     * 「该会话全部行 + 排序 + LIMIT」。无时间行（仅测试夹具会出现）用 {@code IS NOT NULL} 谓词排除，
     * 既保住索引序又不让它被当成最新一条。
     *
     * <p>入参条数即页大小（≤200）。body 截 200 字符：只做列表第二行，全文走消息流 / 详情。
     * LEFT JOIN：查无（有时间的）消息的会话仍出一行，四个摘要列皆 null。
     *
     * <p>{@code accounts} 仍返回这条消息的全部来源，供诊断；会话归属由该行自己的 account 决定，绝不从最新一条猜。
     */
    @Select("""
            <script>
            SELECT c.account         AS account,
                   c.username        AS chatUsername,
                   m.sender_username AS senderUsername,
                   m.type_code       AS typeCode,
                   left(m.body, 200) AS body,
                   m.accounts        AS accounts
              FROM (VALUES <foreach collection="scopes" item="s" separator=",">
                    (#{s.account}::text, #{s.username}::varchar)</foreach>) AS c(account, username)
              LEFT JOIN LATERAL (
                    SELECT m2.sender_username, m2.type_code, m2.body,
                           (SELECT string_agg(DISTINCT sr2.account, ',' ORDER BY sr2.account)
                              FROM wx_message_source_rel sr2
                             WHERE sr2.message_id = m2.id) AS accounts
                      FROM wx_message m2
                     WHERE m2.chat_username = c.username
                       AND m2.create_time IS NOT NULL
                       AND (c.account IS NULL OR EXISTS (SELECT 1 FROM wx_message_source_rel sr
                                WHERE sr.message_id = m2.id AND sr.account = c.account))
                     ORDER BY m2.create_time DESC, m2.id DESC
                     LIMIT 1
              ) m ON true
            </script>
            """)
    List<ChatLastRow> lastMessagesByChats(@Param("scopes") Collection<ChatScope> scopes);

    /** 会话页摘要行（每会话最新一条消息；@Data：MyBatis setter 自动映射，同 MessageRow 约定）。 */
    @Data
    class ChatLastRow {
        private String account;
        private String chatUsername;
        private String senderUsername;
        private String typeCode;
        private String body;
        /** 最新一条消息的来源账号（去重、逗号分隔）。 */
        private String accounts;
    }

    @Select("SELECT count(*) FROM wx_message WHERE chat_username = #{chatUsername}")
    long countByChat(@Param("chatUsername") String chatUsername);

    /** 会话在指定来源账号下的消息数：与旧 count 同为全量 COUNT，不用 LIMIT 改写成别的口径。 */
    @Select("""
            SELECT count(*)
              FROM wx_message m
             WHERE m.chat_username = #{chatUsername}
               AND EXISTS (SELECT 1 FROM wx_message_source_rel sr
                            WHERE sr.message_id = m.id AND sr.account = #{account})
            """)
    long countByChatAndAccount(@Param("chatUsername") String chatUsername, @Param("account") String account);

    /** 去重视图行（API_DESIGN §5.10）：accounts 数组经 to_json 转字符串，服务层再解析成列表。 */
    @Data
    class DedupRow {
        private Long id;
        private String chatUsername;
        private Long serverId;
        private String dedupKey;
        private String senderUsername;
        private OffsetDateTime createTime;
        private String typeName;
        private Long sourceAccounts;
        /** v_wx_message_dedup.accounts（varchar[]）的 JSON 形态，如 ["a","b"] */
        private String accountsJson;
    }

    /**
     * v_wx_message_dedup 分页（视图已聚合好 source_accounts，DB_DESIGN §12.6 不在业务里重算）；
     * 传 IPage 由 PaginationInnerInterceptor 自动加 LIMIT/OFFSET 并跑 count。
     * 不取视图的 body 列（大字段，统计页用不到）。
     */
    @Select("""
            <script>
            SELECT id, chat_username, server_id, dedup_key, sender_username,
                   create_time, type_name, source_accounts, to_json(accounts) AS accounts_json
              FROM v_wx_message_dedup
             <where>
               <if test="chatUsername != null">AND chat_username = #{chatUsername}</if>
             </where>
             ORDER BY create_time DESC NULLS LAST, id DESC
            </script>
            """)
    List<DedupRow> pageDedup(IPage<DedupRow> page, @Param("chatUsername") String chatUsername);

    /**
     * 近 N 天每天的入库量（概览页的趋势图）：按上报批次的开始时间切天。{@code zone} 是调用方给的时区偏移（形如 +08:00，
     * 即管理台所在时区）——{@code started_at} 是 timestamptz，{@code AT TIME ZONE} 之后取 date 得到的就是那边的日历日。
     *
     * <p><b>偏移要按 interval 传，不能按文字传</b>：PostgreSQL 对文字形式的偏移沿用 POSIX 的正负号约定（西为正），
     * {@code AT TIME ZONE '+08:00'} 实际是 UTC−8，切出来的日历日差 16 小时（东八区每天 0 点到 8 点上报的批次会算到
     * 前一天）；写成 {@code ::interval} 才是 ISO 约定的东八区。
     *
     * <p>只读批次日志表（一批一行），不碰消息表。这张表只有 (account, started_at) 索引，不带账号的范围查询是顺序扫描：
     * 批次日志是小表，可以接受；行数涨到几十万以上时再补一个 started_at 的索引。
     */
    @Select("""
            SELECT (started_at AT TIME ZONE #{zone}::interval)::date AS day,
                   count(*)                                   AS batches,
                   count(*) FILTER (WHERE status <> 'OK')     AS failed,
                   coalesce(sum(n_messages), 0)               AS messages,
                   coalesce(sum(n_inserted), 0)               AS inserted
              FROM wx_ingest_batch_log
             WHERE started_at >= #{since} AND started_at < #{until}
             GROUP BY 1
             ORDER BY 1
            """)
    List<DailyIngestRow> dailyIngest(@Param("since") OffsetDateTime since, @Param("until") OffsetDateTime until,
                                     @Param("zone") String zone);

    /** 近 N 天里某一天的入库量（@Data：MyBatis setter 自动映射，同 MessageRow 约定）。 */
    @Data
    class DailyIngestRow {
        private LocalDate day;
        private Long batches;
        private Long failed;
        private Long messages;
        private Long inserted;
    }

    /** 群成员并集视图行（API_DESIGN §5.7 union=true）：跨账号聚合，只有 seen_in_accounts。 */
    @Data
    class UnionMemberRow {
        private String groupUsername;
        private String memberUsername;
        private Long seenInAccounts;
    }

    /**
     * v_wx_group_members_union 分页（union=true）：各账号成员集合的并集 + 见过它的账号数。
     */
    @Select("""
            <script>
            SELECT group_username, member_username, seen_in_accounts
              FROM v_wx_group_members_union
             WHERE group_username = #{groupUsername}
             ORDER BY member_username
            </script>
            """)
    List<UnionMemberRow> pageUnionMembers(IPage<UnionMemberRow> page,
                                          @Param("groupUsername") String groupUsername);

    /**
     * 消息表里出现过的全部会话用户名（订阅命中预览的候选集之一，v1.2.0）：通讯录里没有、只有消息的会话也在，
     * 它们能被 {@code chats} / 按 ID 的条件命中。沿 {@code idx_wx_message_chat_time} 的首列做索引序扫描 + 哈希去重，
     * 不回表；只在预览时按需调用，不进任何周期任务。
     */
    @Select("SELECT DISTINCT chat_username FROM wx_message")
    List<String> selectDistinctChatUsernames();
}
