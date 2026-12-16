package com.wechat.sync.server.subscription.service;

import com.wechat.sync.server.subscription.service.SubscriptionFilter.Entry;
import com.wechat.sync.server.subscription.service.SubscriptionFilter.Parsed;
import com.wechat.sync.server.subscription.service.SubscriptionFilter.Wildcard;
import fun.commons.framework4j.web.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 订阅 filter 的会话范围（v1.2.0：{@code chats} / {@code groups} / {@code contacts}）与通配符的单测——纯内存，
 * 不碰 Spring 也不碰库；真库上的触发 / 补扫两条路径见 {@code SubscriptionDeliveryIntegrationTest}。
 *
 * <ol>
 *   <li>通配符 {@link Wildcard}：{@code *} / {@code ?} / 字面量 / 大小写 / 码点 / 空值 / 回溯矩阵；</li>
 *   <li>规范化：条件数组每一项只留写了的字段、固定键序、整项去重排序、{@code [{}]} 照留、空数组剔除、
 *       数值字面量归一；同一组条件换写法同 hash；</li>
 *   <li>10604 矩阵：不是数组 / 元素不是对象 / 未知字段 / 字段不是字符串 / 超长 / 超 100 项；</li>
 *   <li>会话范围匹配：群聊条件只对群、联系人条件只对单聊、三键之间是「或」、项内字段是「且」、
 *       名称条件认备注、备注条件只认备注、带 accounts 时只认这些账号的名字、通讯录里没有的会话按名称不命中、
 *       范围与其余各键之间是「与」。</li>
 * </ol>
 */
class SubscriptionFilterTest {

    private static final String ACC_A = "wxid_a";
    private static final String ACC_B = "wxid_b";
    private static final String ROOM = "123456@chatroom";
    private static final String FRIEND = "wxid_friend";

    /** 测试用的会话名称目录：群 {@link #ROOM} 在 A 下叫「包邮交流群」、B 下叫「客户群」；联系人 {@link #FRIEND} 备注「张总」昵称「张三」。 */
    private static final ChatDirectory DIRECTORY = ChatDirectory.of(List.of(
            new ChatDirectory.Entry(ACC_A, ROOM, List.of("包邮交流群"), List.of()),
            new ChatDirectory.Entry(ACC_B, ROOM, List.of("客户群"), List.of("重点客户")),
            new ChatDirectory.Entry(ACC_A, FRIEND, List.of("张三"), List.of("张总")),
            new ChatDirectory.Entry(ACC_A, "wxid_named@chatroom", List.of(), List.of("只设了备注的群"))));

    // ==================== 1. 通配符 ====================

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("wildcards")
    void wildcardMatrix(String pattern, String text, boolean expected) {
        assertThat(new Wildcard(pattern).matches(text))
                .as("「%s」 对「%s」 → %s", pattern, text, expected).isEqualTo(expected);
    }

    static Stream<Arguments> wildcards() {
        return Stream.of(
                // 字面量：整串匹配，不是子串
                Arguments.of("abc", "abc", true),
                Arguments.of("abc", "abcd", false),
                Arguments.of("abc", "xabc", false),
                Arguments.of("", "", true),
                Arguments.of("", "a", false),
                // *：任意一串，可以是空
                Arguments.of("*", "", true),
                Arguments.of("*", "anything", true),
                Arguments.of("a*c", "ac", true),
                Arguments.of("a*c", "abbbc", true),
                Arguments.of("a*c", "acx", false),
                Arguments.of("*@chatroom", "123@chatroom", true),
                Arguments.of("*@chatroom", "wxid_abc", false),
                Arguments.of("1*@chatroom", "123@chatroom", true),
                Arguments.of("1*@chatroom", "23@chatroom", false),
                // ?：恰好一个
                Arguments.of("a?c", "abc", true),
                Arguments.of("a?c", "ac", false),
                Arguments.of("a?c", "abbc", false),
                Arguments.of("???", "abc", true),
                Arguments.of("??", "abc", false),
                // 组合与回溯
                Arguments.of("*ab*ab*", "abab", true),
                Arguments.of("*ab*ab*", "aXabYabZ", true),
                Arguments.of("*ab*ab*", "ab", false),
                Arguments.of("a*b*c", "aXbYc", true),
                Arguments.of("a*b*c", "aXbY", false),
                Arguments.of("**", "anything", true),
                Arguments.of("a**b", "ab", true),
                Arguments.of("a*b?c", "axxbzc", true),
                // 不分大小写
                Arguments.of("WXID_*", "wxid_abc", true),
                Arguments.of("John*", "johnny", true),
                Arguments.of("john*", "JOHNNY", true),
                Arguments.of("abc", "ABC", true),
                // 中文与码点：? 按码点算，一个表情 / 生僻字算一个
                Arguments.of("包邮*", "包邮交流群", true),
                Arguments.of("包邮*", "交流群包邮", false),
                Arguments.of("张?", "张三", true),
                Arguments.of("张?", "张", false),
                Arguments.of("张??", "张三", false),
                Arguments.of("客户?", "客户😀", true),
                Arguments.of("客户?", "客户😀😀", false),
                Arguments.of("*😀*", "群😀名", true),
                // 模式里的正则元字符是字面量（这里不是正则）
                Arguments.of("a.c", "abc", false),
                Arguments.of("a.c", "a.c", true),
                Arguments.of("[x]", "[x]", true),
                Arguments.of("a+b", "a+b", true),
                Arguments.of("(a|b)*", "(a|b)zz", true),
                // 微信 id 里的特殊字符
                Arguments.of("gh_*", "gh_abc123", true),
                Arguments.of("*.bat", "x.bat", true),
                Arguments.of("100%*", "100%de", true));
    }

    @Test
    void wildcardNeverMatchesNullAndFoldsEqualityOnThePattern() {
        Wildcard star = new Wildcard("*");
        assertThat(star.matches(null)).as("没有名字 / 备注：任何模式都不命中，* 也不例外").isFalse();
        assertThat(star).isEqualTo(new Wildcard("*")).isNotEqualTo(new Wildcard("?"));
        assertThat(star.toString()).isEqualTo("*");
        assertThat(star.pattern()).isEqualTo("*");
    }

    /** 长模式 + 长文本在最坏形状下也要立刻算完（不是指数级）：{@code *a*a*…a} 对一长串 a。 */
    @Test
    void wildcardStaysFastOnTheWorstCaseShape() {
        String pattern = "*a".repeat(120) + "b";
        String text = "a".repeat(4000);
        long started = System.nanoTime();
        assertThat(new Wildcard(pattern).matches(text)).isFalse();
        assertThat(System.nanoTime() - started).as("双指针回溯是多项式的").isLessThan(2_000_000_000L);
    }

    // ==================== 2. 规范化 ====================

    @Test
    void entriesKeepOnlyWrittenFieldsInAFixedKeyOrderAndSortAndDedupe() {
        Map<String, Object> raw = map("groups", List.of(
                entry(Map.of("remark", "客户", "name", "包邮*")),       // 键序与写法不同
                entry(Map.of("id", "1*@chatroom")),
                entry(Map.of("name", "包邮*", "remark", "客户")),       // 与第一项同义 → 去重
                Map.of(),                                               // {} = 任意群聊，照留
                entry(Map.of("id", "  ", "name", ""))));               // 全空白字段 = {} → 与上一项去重

        assertThat(SubscriptionFilter.toJson(SubscriptionFilter.normalize(raw)))
                .as("项：只留写了的字段、固定 id/name/remark 键序；整项按规范形文本排序去重；[{}] 保留")
                .isEqualTo("{\"groups\":[{\"id\":\"1*@chatroom\"},{\"name\":\"包邮*\",\"remark\":\"客户\"},{}]}");
    }

    @Test
    void numericLiteralsInEntriesAreNormalisedLikeListKeys() {
        assertThat(canonical("{\"contacts\":[{\"id\":123}]}"))
                .as("123 与 \"123\" 是同一个条件（同 hash，uk 才拦得住重复订阅）")
                .isEqualTo(canonical("{\"contacts\":[{\"id\":\"123\"}]}"))
                .isEqualTo("{\"contacts\":[{\"id\":\"123\"}]}");
    }

    @Test
    void emptyArraysAreDroppedButAnEmptyEntryMeansAny() {
        assertThat(canonical("{\"groups\":[],\"contacts\":[{}]}"))
                .as("空数组 = 没设条件；[{}] = 任意单聊，是实打实的条件")
                .isEqualTo("{\"contacts\":[{}]}");
        assertThat(SubscriptionFilter.sha256Hex(canonical("{\"groups\":[{}]}")))
                .isNotEqualTo(SubscriptionFilter.sha256Hex("{}"));
    }

    @Test
    void sameConditionsInAnotherWritingShareTheHash() {
        String one = "{\"chats\":[\"b\",\"a\"],\"contacts\":[{\"id\":\"x\"},{\"name\":\"y\"}],"
                + "\"groups\":[{\"name\":\"z\"}],\"keyword\":\"k\"}";
        String two = "{\"keyword\":\"k\",\"groups\":[{\"name\":\"z\"}],\"contacts\":[{\"name\":\"y\"},{\"id\":\"x\"}],"
                + "\"chats\":[\"a\",\"b\"]}";
        assertThat(SubscriptionFilter.sha256Hex(canonical(one)))
                .as("键序 / 列表序 / 条件项的先后都不影响 hash")
                .isEqualTo(SubscriptionFilter.sha256Hex(canonical(two)));
    }

    @Test
    void parseRoundTripsEntriesAndTreatsScopeAsAndWithTheOtherKeys() {
        Parsed parsed = SubscriptionFilter.parse(
                "{\"chats\":[\"c\"],\"groups\":[{\"id\":\"1*\"},{\"name\":\"包邮*\"}],\"contacts\":[{}],\"type_codes\":[\"1\"]}");

        assertThat(parsed.chats()).containsExactly("c");
        assertThat(parsed.groups()).extracting(Entry::isAny).containsExactly(false, false);
        assertThat(parsed.groups().get(0).id().pattern()).isEqualTo("1*");
        assertThat(parsed.groups().get(1).name().pattern()).isEqualTo("包邮*");
        assertThat(parsed.groups().get(1).id()).isNull();
        assertThat(parsed.contacts()).extracting(Entry::isAny).containsExactly(true);
        assertThat(parsed.hasScope()).isTrue();
        assertThat(parsed.needsNames()).as("有按名称的条件 → 要查名称目录").isTrue();
        assertThat(SubscriptionFilter.parse("{\"groups\":[{\"id\":\"1*\"}]}").needsNames()).isFalse();
        assertThat(SubscriptionFilter.parse("{\"keyword\":\"k\"}").hasScope()).isFalse();

        // 范围与其余各键是「与」：会话在范围内，类型不对照样不命中
        assertThat(parsed.matches(ACC_A, ROOM, "wxid_s", "1", "x", false, DIRECTORY)).isTrue();
        assertThat(parsed.matches(ACC_A, ROOM, "wxid_s", "49", "x", false, DIRECTORY)).isFalse();
    }

    // ==================== 3. 10604 矩阵 ====================

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("invalidEntries")
    void invalidEntryShapesAreRejectedWith10604(String label, String filterJson) {
        assertThatThrownBy(() -> SubscriptionFilter.normalize(parseJson(filterJson)))
                .as("契约 %s：filter=%s 必须被 10604 拒绝", label, filterJson)
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10604));
    }

    static Stream<Arguments> invalidEntries() {
        String over100 = IntStream.rangeClosed(0, 100)
                .mapToObj(i -> "{\"id\":\"" + i + "\"}").collect(Collectors.joining(","));
        return Stream.of(
                Arguments.of("groups 不是数组", "{\"groups\":\"x\"}"),
                Arguments.of("contacts 是字符串数组而不是对象数组", "{\"contacts\":[\"wxid_a\"]}"),
                Arguments.of("元素是 null 以外的标量", "{\"groups\":[42]}"),
                Arguments.of("元素含未知字段", "{\"groups\":[{\"nickname\":\"x\"}]}"),
                Arguments.of("字段是对象", "{\"contacts\":[{\"name\":{\"a\":1}}]}"),
                Arguments.of("字段是布尔", "{\"contacts\":[{\"name\":true}]}"),
                Arguments.of("模式超过 128 字符", "{\"groups\":[{\"name\":\"" + "a".repeat(129) + "\"}]}"),
                Arguments.of("条件超过 100 项", "{\"contacts\":[" + over100 + "]}"));
    }

    @Test
    void oneHundredEntriesAndA128CharPatternAreAccepted() {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            entries.add(Map.of("id", "g" + i));
        }
        Map<String, Object> raw = map("groups", entries);
        raw.put("contacts", List.of(Map.of("name", "a".repeat(128))));
        assertThat(SubscriptionFilter.normalize(raw)).containsKeys("groups", "contacts");
    }

    // ==================== 4. 会话范围匹配 ====================

    /** 判「某 filter 对某条消息（账号 / 会话）是否命中」；发送者、类型、正文、撤回都取不设限的值。 */
    private static boolean hits(String filterJson, String account, String chatUsername) {
        return SubscriptionFilter.parse(filterJson).matches(account, chatUsername, "wxid_s", "1", "hello", false,
                DIRECTORY);
    }

    @Test
    void groupConditionsOnlyApplyToGroupsAndContactConditionsOnlyToDirectChats() {
        assertThat(hits("{\"groups\":[{\"name\":\"包邮*\"}]}", ACC_A, ROOM)).isTrue();
        assertThat(hits("{\"groups\":[{\"name\":\"包邮*\"}]}", ACC_A, FRIEND))
                .as("群聊条件对单聊不生效（哪怕名字对得上）").isFalse();
        assertThat(hits("{\"contacts\":[{\"name\":\"张*\"}]}", ACC_A, FRIEND)).isTrue();
        assertThat(hits("{\"contacts\":[{\"name\":\"张*\"}]}", ACC_A, ROOM))
                .as("联系人条件对群不生效").isFalse();
        assertThat(hits("{\"groups\":[{}],\"contacts\":[{}]}", ACC_A, ROOM)).as("{} = 任意群聊").isTrue();
        assertThat(hits("{\"groups\":[{}]}", ACC_A, FRIEND)).isFalse();
    }

    @Test
    void nameConditionCountsRemarksButRemarkConditionCountsOnlyRemarks() {
        // 微信里给会话设了备注之后显示的就是备注：按名字找会话时备注也算名字
        assertThat(hits("{\"contacts\":[{\"name\":\"张总\"}]}", ACC_A, FRIEND)).isTrue();
        assertThat(hits("{\"contacts\":[{\"remark\":\"张三\"}]}", ACC_A, FRIEND))
                .as("备注条件只认备注").isFalse();
        assertThat(hits("{\"contacts\":[{\"remark\":\"张总\"}]}", ACC_A, FRIEND)).isTrue();
        assertThat(hits("{\"groups\":[{\"name\":\"重点客户\"}]}", ACC_B, ROOM)).as("群的备注也是它的名字").isTrue();
        assertThat(hits("{\"groups\":[{\"remark\":\"包邮交流群\"}]}", ACC_A, ROOM)).isFalse();
        assertThat(hits("{\"groups\":[{\"name\":\"只设了备注*\"}]}", ACC_A, "wxid_named@chatroom"))
                .as("群只设了备注、没有群名：备注就是它的名字").isTrue();
    }

    @Test
    void fieldsInsideOneEntryAreAndWhileEntriesAreOr() {
        // 项内「且」：名字对了、备注不对 → 这一项不命中（限定账号 A：A 名下这个群没有备注）
        assertThat(hits("{\"accounts\":[\"wxid_a\"],\"groups\":[{\"name\":\"包邮*\",\"remark\":\"重点客户\"}]}",
                ACC_A, ROOM)).isFalse();
        // 不限定账号：两个账号的记录合在一起，名字和备注各对上一个也算（同一条记录里有没有同时满足不要求）
        assertThat(hits("{\"groups\":[{\"name\":\"包邮*\",\"remark\":\"重点客户\"}]}", ACC_A, ROOM)).isTrue();
        assertThat(hits("{\"accounts\":[\"wxid_b\"],\"groups\":[{\"name\":\"客户*\",\"remark\":\"重点客户\"}]}",
                ACC_B, ROOM)).isTrue();
        // 项间「或」
        assertThat(hits("{\"contacts\":[{\"id\":\"wxid_other\"},{\"name\":\"张*\"}]}", ACC_A, FRIEND)).isTrue();
    }

    @Test
    void scopeKeysAreOrAmongThemselves() {
        // 选中的会话 ∪ 符合群聊条件的群 ∪ 符合联系人条件的单聊
        String filter = "{\"chats\":[\"wxid_picked\"],\"groups\":[{\"name\":\"包邮*\"}],"
                + "\"contacts\":[{\"remark\":\"张总\"}]}";
        assertThat(hits(filter, ACC_A, "wxid_picked")).as("精确选中的会话（不在通讯录里也行）").isTrue();
        assertThat(hits(filter, ACC_A, ROOM)).as("群聊条件命中的群").isTrue();
        assertThat(hits(filter, ACC_A, FRIEND)).as("联系人条件命中的单聊").isTrue();
        assertThat(hits(filter, ACC_A, "wxid_nobody")).as("三类都不沾的会话不在范围内").isFalse();
        assertThat(hits(filter, ACC_A, "99999@chatroom")).isFalse();
    }

    @Test
    void withoutAnyScopeKeyEveryChatIsInRange() {
        assertThat(hits("{\"keyword\":\"hello\"}", ACC_A, "wxid_nobody")).isTrue();
        assertThat(hits("{}", ACC_A, ROOM)).isTrue();
    }

    @Test
    void accountsNarrowsWhoseNamesCount() {
        String byName = "{\"accounts\":[\"wxid_b\"],\"groups\":[{\"name\":\"客户*\"}]}";
        assertThat(hits(byName, ACC_B, ROOM)).as("B 眼里这个群叫「客户群」").isTrue();
        assertThat(hits("{\"accounts\":[\"wxid_a\"],\"groups\":[{\"name\":\"客户*\"}]}", ACC_A, ROOM))
                .as("A 眼里它叫「包邮交流群」：带了 accounts，名字只认 A 名下的").isFalse();
        assertThat(hits(byName, ACC_A, ROOM)).as("账号条件本身不满足").isFalse();
        // 不带 accounts：哪个账号的记录都算
        assertThat(hits("{\"groups\":[{\"name\":\"客户*\"}]}", ACC_A, ROOM)).isTrue();
    }

    @Test
    void idPatternsWorkWithoutADirectoryButNamePatternsNeedOne() {
        ChatDirectory empty = ChatDirectory.EMPTY;
        Parsed byId = SubscriptionFilter.parse("{\"groups\":[{\"id\":\"1*@chatroom\"}]}");
        Parsed byName = SubscriptionFilter.parse("{\"groups\":[{\"name\":\"包邮*\"}]}");

        assertThat(byId.matches(ACC_A, ROOM, "wxid_s", "1", "x", false, empty))
                .as("通讯录里没有这个群：按 ID 照常能判").isTrue();
        assertThat(byName.matches(ACC_A, ROOM, "wxid_s", "1", "x", false, empty))
                .as("按名称：没有名字就不命中（宁窄勿宽）").isFalse();
        assertThat(byName.matches(ACC_A, ROOM, "wxid_s", "1", "x", false, DIRECTORY)).isTrue();
        assertThat(byName.matches(ACC_A, ROOM, "wxid_s", "1", "x", false))
                .as("六参重载 = 不带名称目录").isFalse();
        assertThat(SubscriptionFilter.parse("{\"groups\":[{\"name\":\"x\"}]}")
                .matches(ACC_A, null, "wxid_s", "1", "x", false, DIRECTORY))
                .as("消息没有会话名：设了范围就一律不命中").isFalse();
    }

    @Test
    void revokedAndKeywordStillApplyInsideTheScope() {
        String filter = "{\"groups\":[{}],\"keyword\":\"order\"}";
        assertThat(SubscriptionFilter.parse(filter).matches(ACC_A, ROOM, "wxid_s", "1", "in order", false, DIRECTORY))
                .as("会话在范围内、关键字也对 → 命中").isTrue();
        assertThat(SubscriptionFilter.parse(filter).matches(ACC_A, ROOM, "wxid_s", "1", "hello", false, DIRECTORY))
                .as("在范围内但关键字不对 → 不命中").isFalse();
        assertThat(SubscriptionFilter.parse("{\"groups\":[{}],\"include_revoked\":false}")
                .matches(ACC_A, ROOM, "wxid_s", "1", "x", true, DIRECTORY)).isFalse();
    }

    @Test
    void scopeMatchTellsWhichKindHitAndAllMeansUnscoped() {
        Parsed filter = SubscriptionFilter.parse("{\"chats\":[\"c\"],\"groups\":[{}],\"contacts\":[{\"id\":\"f*\"}]}");
        assertThat(filter.scopeMatch("c", DIRECTORY)).isEqualTo("chats");
        assertThat(filter.scopeMatch(ROOM, DIRECTORY)).isEqualTo("groups");
        assertThat(filter.scopeMatch("friend", DIRECTORY)).isEqualTo("contacts");
        assertThat(filter.scopeMatch("someone", DIRECTORY)).isNull();
        assertThat(SubscriptionFilter.parse("{}").scopeMatch(ROOM, DIRECTORY)).as("没设范围 = 不再按类区分").isNull();
    }

    // ==================== 目录本身 ====================

    @Test
    void directoryKeepsEveryAccountsNamesUnderOneUsernameAndSkipsNamelessEntries() {
        ChatInfo both = DIRECTORY.lookup(ROOM, null);
        assertThat(both.group()).isTrue();
        assertThat(both.names()).containsExactly("包邮交流群", "客户群");
        assertThat(both.remarks()).containsExactly("重点客户");
        assertThat(both.displayName()).isEqualTo("重点客户");

        assertThat(DIRECTORY.lookup(ROOM, Set.of(ACC_A)).names()).containsExactly("包邮交流群");
        assertThat(DIRECTORY.lookup(ROOM, Set.of("wxid_none"))).isEqualTo(ChatInfo.of(ROOM));
        assertThat(DIRECTORY.lookup("wxid_unknown", null)).satisfies(c -> {
            assertThat(c.username()).isEqualTo("wxid_unknown");
            assertThat(c.group()).isFalse();
            assertThat(c.names()).isEmpty();
        });
        assertThat(DIRECTORY.lookup(null, null).username()).isNull();
        assertThat(DIRECTORY.usernames()).containsExactlyInAnyOrder(ROOM, FRIEND, "wxid_named@chatroom");

        // 没有用户名的、只有空白名字的记录不进目录；空白裁掉、去重
        ChatDirectory mixed = ChatDirectory.of(List.of(
                new ChatDirectory.Entry(ACC_A, " ", List.of("x"), List.of()),
                new ChatDirectory.Entry(ACC_A, "wxid_x", List.of(" ", ""), List.of()),
                new ChatDirectory.Entry(ACC_A, "wxid_y", List.of(" 名字 ", "名字"), List.of("备注", "备注"))));
        assertThat(mixed.usernames()).containsExactly("wxid_y");
        assertThat(mixed.lookup("wxid_x", null).names()).isEmpty();
        assertThat(mixed.lookup("wxid_y", null).names()).containsExactly("名字");
        assertThat(mixed.lookup("wxid_y", null).remarks()).containsExactly("备注");
        assertThat(ChatDirectory.of(null).isEmpty()).isTrue();
        assertThat(ChatDirectory.of(List.of()).isEmpty()).isTrue();
        assertThat(ChatDirectory.of(List.of(new ChatDirectory.Entry(null, "wxid_y", List.of("名字"), List.of()))))
                .as("没有账号的记录也算（名字不分账号）").isNotEqualTo(ChatDirectory.EMPTY);
        assertThat(ChatDirectory.EMPTY.lookup(FRIEND, null).names()).isEmpty();
        assertThat(ChatInfo.of("x@chatroom").group()).isTrue();
    }

    // ==================== 造数辅助 ====================

    private static Map<String, Object> map(String key, Object value) {
        Map<String, Object> out = new HashMap<>();
        out.put(key, value);
        return out;
    }

    /** 造一个会被改成「键序不同」的条件项（LinkedHashMap 的迭代序即插入序，足够表达「写法不同」）。 */
    private static Map<String, Object> entry(Map<String, Object> fields) {
        return new java.util.LinkedHashMap<>(fields);
    }

    private static String canonical(String filterJson) {
        return SubscriptionFilter.toJson(SubscriptionFilter.normalize(parseJson(filterJson)));
    }

    private static Map<String, Object> parseJson(String json) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, Map.class);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }
}
