package com.wechat.sync.server.subscription.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import fun.commons.framework4j.web.ApiException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 订阅 filter 的单一事实源（SUBSCRIPTION_DESIGN §2.2）：校验 / 规范化 / filter_hash / 匹配谓词
 * 全在这一份实现——{@link SubscriptionService}（create / update 落库侧）、{@link SubscriptionMatcher}
 * （内存匹配侧）、{@link SubscriptionBackstopService}（补扫侧）与 {@link SubscriptionPreviewService}
 * （命中预览）都只调它，杜绝「写入口径」与「匹配口径」两处漂移。
 *
 * <p><b>八个键</b>：键之间 AND（例外见「会话范围」）；数组值 = IN 精确；全部可选；{@code '{}'} = 全量订阅。
 * <pre>
 * accounts        账号精确（匹配用 ingest 自带 account，不查来源表；SQL 补扫才 join 来源表）
 * senders         发送者精确（sender_username；条件存在而消息 sender 缺失 → 不命中）
 * type_codes      类型码精确（String 化比较，"1"/"49"/"10002"）
 * keyword         body 大小写敏感子串（≤64 字符）
 * include_revoked 缺省 true；false 时滤掉 is_revoked=true 的消息
 * </pre>
 *
 * <p><b>会话范围（v1.2.0）</b>：{@code chats} / {@code groups} / {@code contacts} 三键之间是「或」——
 * 消息所在会话被其中<b>任意一个</b>命中，就算在范围内；三键都没设 = 全部会话。范围与其余键之间仍是「与」。
 * <pre>
 * chats           ["wxid_…", "xxx@chatroom", …]   会话精确（chat_username）
 * groups          [{"id"?, "name"?, "remark"?}, …]  只对群聊（chat_username 以 @chatroom 结尾）生效
 * contacts        [{"id"?, "name"?, "remark"?}, …]  只对单聊生效（id = 对方用户名 = chat_username）
 * </pre>
 * 条件数组里的每一项是一个「且」：写了的字段都要对上才算这一项命中；数组里任一项命中即算这一类命中；
 * 三个字段都留空的 {@code {}} = 任意群聊 / 任意单聊。字段值是通配符模式（{@link Wildcard}）：
 * {@code *} 任意一串字符、{@code ?} 任意一个字符、不分大小写。
 * <ul>
 *   <li>{@code id}：会话的用户名；</li>
 *   <li>{@code name}：会话叫得出口的名字——昵称（wx_contact.nick_name）、群名（wx_group.display_name）、
 *       会话显示名（wx_conversation.display_name）、<b>以及备注</b>（微信里给会话设了备注之后显示的就是备注，
 *       按名字找会话时两种都该算）；</li>
 *   <li>{@code remark}：只认备注（wx_contact.remark）。</li>
 * </ul>
 * 名称与备注取自各账号自己的通讯录 / 群 / 会话行（{@link ChatDirectory}）；带 {@code accounts} 时只认这些账号
 * 名下的记录。通讯录里没有的会话没有名字：按名称 / 备注的条件对它不命中（宁窄勿宽），按 ID 的条件照常能判。
 *
 * <p><b>规范化（v1.1）</b>：键排序（TreeMap）+ 去空值 + 列表去重排序 +
 * <b>数值与字符串值按字符串字面量归一</b>（{@code 25} 与 {@code "25"} 同 hash，杜绝同义两形
 * 漏判重复）；{@code include_revoked=true}（语义缺省）不落键——显式 true 与缺省在规范形里等价。
 * 条件数组（v1.2.0）：每项只留写了的字段、固定 id / name / remark 的键序，整项去重后按规范形文本排序——
 * 同一组条件换个写法、换个先后，hash 相同。
 * filter_hash = 规范形 JSON（TreeMap 序列化，键序确定）的 sha256 小写十六进制。
 */
public final class SubscriptionFilter {

    /** filter 支持的全部键（未知键 → 10604，防拼写错误静默失效） */
    public static final Set<String> SUPPORTED_KEYS = Set.of("accounts", "chats", "senders", "type_codes", "keyword",
            "include_revoked", "groups", "contacts");

    /** 数组条件键（值必须是字符串数组；≤{@link #MAX_LIST_ITEMS} 项） */
    private static final Set<String> LIST_KEYS = Set.of("accounts", "chats", "senders", "type_codes");

    /** 会话范围条件键（值是条件对象数组，每项 {id, name, remark}） */
    private static final Set<String> ENTRY_KEYS = Set.of("groups", "contacts");

    /** 条件对象里允许的字段，也是规范形里的键序 */
    private static final List<String> ENTRY_FIELDS = List.of("id", "name", "remark");

    /** 群聊的用户名后缀（口径同 ingest 的 is_group：chat_username 以它结尾就是群） */
    public static final String GROUP_SUFFIX = "@chatroom";

    /** 单个数组条件的最大项数（§9 10604：列表>100 拒绝，防全表级条件滥用） */
    public static final int MAX_LIST_ITEMS = 100;

    /** keyword 最大长度（§9 10604：>64 字符拒绝） */
    public static final int KEYWORD_MAX = 64;

    /** 通配符模式最大长度（名称 / 备注列宽 128；超长 → 10604） */
    public static final int PATTERN_MAX = 128;

    private static final String KEY_KEYWORD = "keyword";
    private static final String KEY_INCLUDE_REVOKED = "include_revoked";

    /** 规范形序列化/解析共用（TreeMap 进 → 键序确定出；线程安全） */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SubscriptionFilter() {
    }

    /**
     * 校验 + 规范化原始 filter（create / update 入口）。非法即抛 10604（SUBSCRIPTION_FILTER_INVALID）：
     * 未知键 / 数组值非 List / 列表>100 / keyword>64 / include_revoked 非布尔 / 条件数组元素不是对象、
     * 含未知字段、字段不是字符串、模式>128。
     * null 值与缺键同义（跳过）；空数组/空串视为「未设条件」（跳过）——条件数组例外：{@code [{}]} 是
     * 「任意」，照留。
     *
     * @return 规范形（TreeMap，可直接序列化为落库 JSON 文本）；{@code raw == null} → 空 Map（全量订阅）
     */
    public static Map<String, Object> normalize(Map<String, Object> raw) {
        Map<String, Object> out = new TreeMap<>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        for (String key : raw.keySet()) {
            if (!SUPPORTED_KEYS.contains(key)) {
                throw invalid("未知 filter 键: " + key);
            }
            Object value = raw.get(key);
            if (value == null) {
                continue;                       // null = 未设条件（与缺键同义）
            }
            if (LIST_KEYS.contains(key)) {
                if (!(value instanceof List<?> list)) {
                    throw invalid(key + " 必须是字符串数组");
                }
                if (list.size() > MAX_LIST_ITEMS) {
                    throw invalid(key + " 超过最大 " + MAX_LIST_ITEMS + " 项");
                }
                TreeSet<String> items = new TreeSet<>();
                for (Object item : list) {
                    if (item == null) {
                        continue;
                    }
                    String s = String.valueOf(item).trim();   // 字符串字面量归一：25 → "25"
                    if (!s.isEmpty()) {
                        items.add(s);
                    }
                }
                if (!items.isEmpty()) {
                    out.put(key, new ArrayList<>(items));     // 去重 + 排序（确定序）
                }
            } else if (ENTRY_KEYS.contains(key)) {
                normalizeEntries(key, value, out);
            } else if (KEY_KEYWORD.equals(key)) {
                String s = String.valueOf(value).trim();
                if (s.isEmpty()) {
                    continue;
                }
                if (s.length() > KEYWORD_MAX) {
                    throw invalid("keyword 超过最大 " + KEYWORD_MAX + " 字符");
                }
                out.put(key, s);
            } else {                                      // include_revoked
                Boolean b = toBoolean(value);
                if (b == null) {
                    throw invalid("include_revoked 必须是布尔（true/false）");
                }
                if (!b) {
                    out.put(key, Boolean.FALSE);          // 缺省 true → 仅 false 落键（规范形等价收敛）
                }
            }
        }
        return out;
    }

    /** 规范形 → 落库 JSON 文本（键序确定；空 Map → "{}" = 全量订阅）。条件数组里的一项也是经它出规范形文本的。 */
    public static String toJson(Map<String, ?> normalized) {
        try {
            return MAPPER.writeValueAsString(normalized == null ? Map.of() : normalized);
        } catch (Exception e) {                          // 规范形全为 String/Boolean/List/Map，理论不可达
            throw new IllegalStateException("filter 序列化失败: " + e.getMessage(), e);
        }
    }

    /** filter_hash：规范化 JSON 文本的 sha256 小写十六进制（VARCHAR(64) 口径）。 */
    public static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {           // JVM 必带 SHA-256
            throw new IllegalStateException(e);
        }
    }

    /**
     * 落库 JSON 文本 → 匹配谓词（matcher refresh / 补扫 / 预览用）。文本损坏/形态异常抛
     * {@link IllegalArgumentException}（调用方逐订阅 catch 跳过，不让一颗坏订阅拖垮快照）。
     */
    public static Parsed parse(String filterJson) {
        if (filterJson == null || filterJson.isBlank() || "{}".equals(filterJson.trim())) {
            return Parsed.ALL;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = MAPPER.readValue(filterJson, Map.class);
            return new Parsed(
                    toStringSet(map.get("accounts")),
                    toStringSet(map.get("chats")),
                    toStringSet(map.get("senders")),
                    toStringSet(map.get("type_codes")),
                    map.get("keyword") == null ? null : String.valueOf(map.get("keyword")),
                    !Boolean.FALSE.equals(toNullableBoolean(map.get("include_revoked"))),
                    toEntries(map.get("groups")),
                    toEntries(map.get("contacts")));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("filter 解析失败: " + e.getMessage(), e);
        }
    }

    // ==================== 内部：条件数组 ====================

    /** groups / contacts 的规范化：每项 → 只留写了的字段的有序 Map；整项去重，按规范形文本排序。 */
    private static void normalizeEntries(String key, Object value, Map<String, Object> out) {
        if (!(value instanceof List<?> list)) {
            throw invalid(key + " 必须是由条件对象组成的数组");
        }
        if (list.size() > MAX_LIST_ITEMS) {
            throw invalid(key + " 超过最大 " + MAX_LIST_ITEMS + " 项");
        }
        // 键 = 该项的规范形文本（去重 + 确定序），值 = 规范形本身
        TreeMap<String, Map<String, String>> unique = new TreeMap<>();
        for (int i = 0; i < list.size(); i++) {
            Map<String, String> entry = normalizeEntry(key, i, list.get(i));
            unique.put(toJson(entry), entry);
        }
        if (!unique.isEmpty()) {                        // 空数组 = 未设条件；[{}] = 任意，照留
            out.put(key, new ArrayList<>(unique.values()));
        }
    }

    private static Map<String, String> normalizeEntry(String key, int index, Object item) {
        if (!(item instanceof Map<?, ?> map)) {
            throw invalid(key + "[" + index + "] 必须是对象（字段 id / name / remark）");
        }
        for (Object field : map.keySet()) {
            if (!ENTRY_FIELDS.contains(String.valueOf(field))) {
                throw invalid(key + "[" + index + "] 含未知字段: " + field);
            }
        }
        Map<String, String> entry = new LinkedHashMap<>();       // 固定 id / name / remark 的键序
        for (String field : ENTRY_FIELDS) {
            Object value = map.get(field);
            if (value == null) {
                continue;
            }
            if (!(value instanceof String || value instanceof Number)) {
                throw invalid(key + "[" + index + "]." + field + " 必须是字符串");
            }
            String pattern = String.valueOf(value).trim();      // 数值字面量归一，同列表键
            if (pattern.isEmpty()) {
                continue;                                       // 空串 = 该字段没写条件
            }
            if (pattern.length() > PATTERN_MAX) {
                throw invalid(key + "[" + index + "]." + field + " 超过最大 " + PATTERN_MAX + " 字符");
            }
            entry.put(field, pattern);
        }
        return entry;
    }

    /** parse 侧宽松读条件数组：非 List → null；不是对象的元素、不是字符串的字段跳过（落库文本已经 create 校验过）。 */
    private static List<Entry> toEntries(Object value) {
        if (!(value instanceof List<?> list)) {
            return null;
        }
        List<Entry> entries = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                entries.add(new Entry(wildcard(map.get("id")), wildcard(map.get("name")),
                        wildcard(map.get("remark"))));
            }
        }
        return entries.isEmpty() ? null : entries;
    }

    private static Wildcard wildcard(Object value) {
        return value instanceof String s && !s.isBlank() ? new Wildcard(s.trim()) : null;
    }

    // ==================== 内部：通用 ====================

    /** 10604 工厂（WxErrorCode 同文案口径）。 */
    private static ApiException invalid(String reason) {
        return new ApiException(
                com.wechat.sync.server.common.WxErrorCode.SUBSCRIPTION_FILTER_INVALID,
                "订阅 filter 非法: " + reason);
    }

    /** include_revoked 宽松读：Boolean 直收；"true"/"false" 字符串字面量归一（v1.1）；其余 null=非法。 */
    private static Boolean toBoolean(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            if ("true".equalsIgnoreCase(s.trim())) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(s.trim())) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    /** parse 侧宽松读：null/非 List → null（=未设条件；parse 对落库文本信任 create 已校验）。 */
    private static Set<String> toStringSet(Object value) {
        if (!(value instanceof List<?> list)) {
            return null;
        }
        TreeSet<String> items = new TreeSet<>();
        for (Object item : list) {
            if (item != null) {
                String s = String.valueOf(item).trim();
                if (!s.isEmpty()) {
                    items.add(s);
                }
            }
        }
        return items.isEmpty() ? null : items;
    }

    private static Boolean toNullableBoolean(Object value) {
        return value == null ? null : toBoolean(value);
    }

    // ==================== 类型 ====================

    /**
     * 通配符模式（会话范围条件的字段值）。{@code *} = 任意一串字符（可以是空），{@code ?} = 任意一个字符
     * （按码点算，一个生僻字 / 表情也算一个），其余字符按字面比较；<b>不分大小写</b>。
     *
     * <p>没用正则：模式是管理员随手写的，{@code *a*a*a*…} 这种交给正则引擎是指数级回溯，而匹配跑在
     * ingest 的事务里；这里是经典的双指针回溯算法，最坏也是「模式长 × 文本长」。
     */
    public static final class Wildcard {
        private static final int STAR = '*';
        private static final int ANY = '?';

        private final String pattern;
        private final int[] codes;

        Wildcard(String pattern) {
            this.pattern = pattern;
            this.codes = fold(pattern);
        }

        /** 原始模式（写进去的样子）。 */
        public String pattern() {
            return pattern;
        }

        /** 整串匹配；{@code text} 为 null（没有名字 / 备注）一律不命中。 */
        public boolean matches(String text) {
            if (text == null) {
                return false;
            }
            int[] value = fold(text);
            int p = 0;               // 模式里走到哪
            int t = 0;               // 文本里走到哪
            int star = -1;           // 最近一个 * 在模式里的位置（没有遇到过是 -1）
            int mark = 0;            // 那个 * 已经吃掉了文本的哪里（回溯点）
            while (t < value.length) {
                if (p < codes.length && (codes[p] == ANY || codes[p] == value[t])) {
                    p++;
                    t++;
                } else if (p < codes.length && codes[p] == STAR) {
                    star = p++;
                    mark = t;
                } else if (star >= 0) {
                    p = star + 1;                // 对不上：让最近的 * 多吃一个字符，重来
                    t = ++mark;
                } else {
                    return false;
                }
            }
            while (p < codes.length && codes[p] == STAR) {
                p++;                               // 文本走完：模式里剩下的只能是 *
            }
            return p == codes.length;
        }

        /** 折成小写码点序列（模式与文本同一种折法，比较才一致）。 */
        private static int[] fold(String text) {
            return text.toLowerCase(Locale.ROOT).codePoints().toArray();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Wildcard other && pattern.equals(other.pattern);
        }

        @Override
        public int hashCode() {
            return pattern.hashCode();
        }

        @Override
        public String toString() {
            return pattern;
        }
    }

    /** 会话范围条件里的一项：写了的字段都要对上（且）；全空 = 任意。 */
    public record Entry(Wildcard id, Wildcard name, Wildcard remark) {

        /** 这一项是否命中某个会话。 */
        public boolean matches(ChatInfo chat) {
            if (id != null && !id.matches(chat.username())) {
                return false;
            }
            if (name != null && !hits(name, chat.names()) && !hits(name, chat.remarks())) {
                return false;                       // 名称条件：叫得出口的名字都算，备注也算
            }
            if (remark != null && !hits(remark, chat.remarks())) {
                return false;
            }
            return true;
        }

        /** 三个字段都没写（{@code {}}）。 */
        public boolean isAny() {
            return id == null && name == null && remark == null;
        }

        private static boolean hits(Wildcard pattern, List<String> values) {
            for (String value : values) {
                if (pattern.matches(value)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** 匹配谓词（不可变，快照元素持有；八个字段全 null/false 即 ALL 语义）。 */
    public record Parsed(Set<String> accounts, Set<String> chats, Set<String> senders,
                         Set<String> typeCodes, String keyword, boolean includeRevoked,
                         List<Entry> groups, List<Entry> contacts) {

        /** 全量订阅谓词（'{}'）。 */
        public static final Parsed ALL =
                new Parsed(null, null, null, null, null, true, null, null);

        /** 范围里有没有「按名称 / 备注」的条件（有才需要查会话名称目录）。 */
        public boolean needsNames() {
            return hasNamePattern(groups) || hasNamePattern(contacts);
        }

        /** 有没有任何会话范围条件（都没有 = 全部会话）。 */
        public boolean hasScope() {
            return chats != null || groups != null || contacts != null;
        }

        /**
         * 八键 AND 判定（§2.2 + 会话范围）。{@code account} 来自 ingest 自带参数（不查来源表，§3.3）；
         * 条件存在而对应字段为 null → 不命中（显式 allowlist 不命中未知值，宁窄勿宽）。
         * {@code directory} 是会话名称目录（按名称 / 备注的条件靠它；没有目录时这些条件一律不命中）。
         */
        public boolean matches(String account, String chatUsername, String senderUsername,
                               String typeCode, String body, boolean isRevoked, ChatDirectory directory) {
            if (accounts != null && (account == null || !accounts.contains(account))) {
                return false;
            }
            if (senders != null && (senderUsername == null || !senders.contains(senderUsername))) {
                return false;
            }
            if (typeCodes != null && (typeCode == null || !typeCodes.contains(typeCode))) {
                return false;
            }
            if (keyword != null && (body == null || !body.contains(keyword))) {
                return false;
            }
            if (hasScope() && scopeMatch(chatUsername, directory) == null) {
                return false;
            }
            return includeRevoked || !isRevoked;
        }

        /** 不带会话名称目录的判定（只有不靠名称 / 备注的条件能命中）。 */
        public boolean matches(String account, String chatUsername, String senderUsername,
                               String typeCode, String body, boolean isRevoked) {
            return matches(account, chatUsername, senderUsername, typeCode, body, isRevoked, ChatDirectory.EMPTY);
        }

        /**
         * 会话被范围里的哪一类命中（补扫与触发共用）：{@code "chats"} / {@code "groups"} / {@code "contacts"}；
         * 没设范围（全部会话）恒为 null——调用方先看 {@link #hasScope()}。
         * 只有带「按名称 / 备注」的条件才去查名称目录，其余只凭用户名就能判。
         */
        public String scopeMatch(String chatUsername, ChatDirectory directory) {
            return scopeMatch(needsNames() ? directory.lookup(chatUsername, accounts) : ChatInfo.of(chatUsername));
        }

        /**
         * 会话被范围里的哪一类命中：{@code "chats"} / {@code "groups"} / {@code "contacts"}；
         * 没设范围（全部会话）或没命中 → null。
         */
        public String scopeMatch(ChatInfo chat) {
            if (chats != null && chat.username() != null && chats.contains(chat.username())) {
                return "chats";
            }
            if (chat.group() && groups != null && anyMatches(groups, chat)) {
                return "groups";
            }
            if (!chat.group() && contacts != null && anyMatches(contacts, chat)) {
                return "contacts";
            }
            return null;
        }

        private static boolean anyMatches(List<Entry> entries, ChatInfo chat) {
            for (Entry entry : entries) {
                if (entry.matches(chat)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean hasNamePattern(List<Entry> entries) {
            if (entries == null) {
                return false;
            }
            for (Entry entry : entries) {
                if (entry.name() != null || entry.remark() != null) {
                    return true;
                }
            }
            return false;
        }
    }
}
