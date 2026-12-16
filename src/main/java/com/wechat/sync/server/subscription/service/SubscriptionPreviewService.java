package com.wechat.sync.server.subscription.service;

import com.wechat.sync.server.query.mapper.WxMessageQueryMapper;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.ChatPreviewVO;
import com.wechat.sync.server.subscription.dto.SubscriptionAdminVOs.SubscriptionPreviewVO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 命中预览（{@code subscription.preview}，v1.2.0）：一份会话范围条件现在命中哪些会话——管理台订阅表单
 * 边填边看的那一行「命中 N 个会话」。通配条件是盲写的话，写错一个字就静默订阅到空；这里给一个即时反馈。
 *
 * <p>判定的三样东西与真正投递时<b>完全同源</b>：条件走同一个 {@link SubscriptionFilter#normalize} /
 * {@link SubscriptionFilter#parse}（保存时合法的，预览时一样合法；保存时 10604 的，预览当场报出来），
 * 名称取匹配器快照里的 {@link ChatDirectory}（触发与补扫用的就是它），所以「预览说命中」和「消息来了会入队」
 * 是同一份语义，不会各说各话。
 *
 * <p>候选会话 = 名称目录里有名字的会话 ∪ 消息表里出现过的会话（后者兜住通讯录里没有、只有消息的会话：
 * 它们能被 {@code chats} / 按 ID 的条件命中）。按需查库（带 groups / contacts 条件、或没设范围要总数的预览，
 * 每次一条 DISTINCT 查询，消息表索引序扫描），不进快照——快照 30 秒刷一次，没必要为预览常驻这一条聚合。
 *
 * <p><b>只带 {@code chats}</b>（精确清单、没有 groups / contacts）时不走候选集：清单里的每个会话都必然命中，
 * 直接按清单逐个取名字——不查库，只有内存里的名称目录。管理台靠这个形态把一批会话 ID 换成显示名
 * （列表的条件摘要、表单里已选的会话、选择会话弹窗）：这里的名字与条件判定用的是同一份目录，群名、会话显示名、
 * 备注都认，不会出现「条件按群名命中了、界面上却只看得到 {@code xxx@chatroom}」。一次最多回 {@link #LIMIT} 个。
 */
@Service
@RequiredArgsConstructor
public class SubscriptionPreviewService {

    /** 回执里最多列多少个会话（超出只给总数）。 */
    public static final int LIMIT = 50;

    /** 排序：选中的会话在最前，其后是群聊、单聊两类条件命中的。 */
    private static final List<String> KIND_ORDER = List.of("chats", "groups", "contacts");

    private final SubscriptionMatcher matcher;
    private final WxMessageQueryMapper messageQueryMapper;

    public SubscriptionPreviewVO preview(Map<String, Object> rawFilter) {
        Map<String, Object> normalized = SubscriptionFilter.normalize(rawFilter);
        SubscriptionFilter.Parsed filter = SubscriptionFilter.parse(SubscriptionFilter.toJson(normalized));
        ChatDirectory directory = matcher.directory();
        List<ChatPreviewVO> hits = new ArrayList<>();
        if (filter.groups() == null && filter.contacts() == null) {
            // 没有按条件（通配）找会话的键：候选集只可能是 chats 那份精确清单——不必把「全部已知会话」过一遍，
            // 也就不必查那一条 DISTINCT。管理台拿这个形态把一批会话 ID 换成显示名（与条件判定同一份名称目录）
            if (!filter.hasScope()) {
                return new SubscriptionPreviewVO(false, knownChats(directory).size(), false, List.of());
            }
            for (String username : filter.chats()) {
                hits.add(hit(username, "chats", directory, filter));
            }
        } else {
            for (String username : knownChats(directory)) {
                ChatInfo chat = directory.lookup(username, filter.accounts());
                String matchedBy = filter.scopeMatch(chat);
                if (matchedBy != null) {
                    hits.add(new ChatPreviewVO(username, chat.group(), first(chat.names()), first(chat.remarks()),
                            matchedBy));
                }
            }
        }
        Collator collator = Collator.getInstance(Locale.CHINA);
        Comparator<ChatPreviewVO> order = Comparator
                .comparingInt((ChatPreviewVO c) -> KIND_ORDER.indexOf(c.matchedBy()))
                .thenComparing(ChatPreviewVO::username, Comparator.comparingInt(u -> isGroup(u) ? 0 : 1))
                .thenComparing(c -> displayName(c), collator)
                .thenComparing(ChatPreviewVO::username);
        hits.sort(order);
        boolean truncated = hits.size() > LIMIT;
        return new SubscriptionPreviewVO(true, hits.size(), truncated,
                truncated ? List.copyOf(hits.subList(0, LIMIT)) : List.copyOf(hits));
    }

    /**
     * 已知会话的全集：名称目录里有名字的 ∪ 消息表里出现过的（一条 DISTINCT 查询）。只有带 groups / contacts
     * 条件、或没设范围的预览才需要它。
     */
    private Set<String> knownChats(ChatDirectory directory) {
        Set<String> usernames = new LinkedHashSet<>(directory.usernames());
        usernames.addAll(messageQueryMapper.selectDistinctChatUsernames());
        return usernames;
    }

    /** {@code chats} 精确清单里的一项：一定命中；名字 / 备注取名称目录（没有就是 null，由管理台回退显示用户名）。 */
    private static ChatPreviewVO hit(String username, String matchedBy, ChatDirectory directory,
                                     SubscriptionFilter.Parsed filter) {
        ChatInfo chat = directory.lookup(username, filter.accounts());
        return new ChatPreviewVO(username, chat.group(), first(chat.names()), first(chat.remarks()), matchedBy);
    }

    private static boolean isGroup(String username) {
        return username.endsWith(SubscriptionFilter.GROUP_SUFFIX);
    }

    /** 与管理台的显示口径一致：备注 → 名字 → 用户名。 */
    private static String displayName(ChatPreviewVO chat) {
        return chat.remark() != null ? chat.remark() : chat.name() != null ? chat.name() : chat.username();
    }

    private static String first(List<String> values) {
        return values.isEmpty() ? null : values.get(0);
    }
}
