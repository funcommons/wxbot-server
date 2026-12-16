package com.wechat.sync.server.subscription.service;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 会话名称目录（订阅按名称 / 备注匹配会话时查的那张表）：用户名 → 各账号名下记录的名字与备注。
 *
 * <p>不可变；由 {@link ChatDirectoryLoader} 从 wx_contact（昵称、备注）/ wx_group（群名）/
 * wx_conversation（会话显示名）载入，随订阅快照每 30 秒换一份整的（触发在 ingest 事务内，<b>零额外 DB 读</b>，
 * SUBSCRIPTION_DESIGN §3.3 的约束不变）。按用户名存、不带账号维度：消息是跨账号的全局事实（wx_message 没有账号列），
 * 同一个会话在几个账号下各有一份记录时都挂在这一个用户名下面，查询时再按订阅的 {@code accounts} 条件裁
 * （见 {@link #lookup}）。
 *
 * <p>通讯录里没有的会话（只有消息、没同步到联系人的会话）不在目录里：它只有用户名，{@link #lookup} 照样给出
 * 一个只有用户名的 {@link ChatInfo}——按 ID 的条件能判，按名称 / 备注的不命中。
 */
public final class ChatDirectory {

    /** 「有用户名、没有名字」的占位（消息没有会话名时用）。 */
    static final ChatInfo NONE = new ChatInfo(null, false, List.of(), List.of());

    public static final ChatDirectory EMPTY = new ChatDirectory(Map.of());

    /**
     * 一个账号名下关于某个会话的名称记录。
     *
     * @param account  记录所属的账号
     * @param username 会话用户名
     * @param names    昵称 / 群名 / 会话显示名（已去掉空值）
     * @param remarks  备注（已去掉空值）
     */
    public record Entry(String account, String username, List<String> names, List<String> remarks) {
    }

    private final Map<String, List<Entry>> byUsername;

    private ChatDirectory(Map<String, List<Entry>> byUsername) {
        this.byUsername = byUsername;
    }

    /** 由一批记录建目录（空值、空用户名、空白名字都丢掉）。 */
    public static ChatDirectory of(Collection<Entry> entries) {
        Map<String, List<Entry>> index = new HashMap<>();
        if (entries != null) {
            for (Entry entry : entries) {
                if (entry == null || entry.username() == null || entry.username().isBlank()) {
                    continue;
                }
                Entry clean = new Entry(entry.account(), entry.username(), clean(entry.names()), clean(entry.remarks()));
                if (clean.names().isEmpty() && clean.remarks().isEmpty()) {
                    continue;                           // 这一条没带来任何名字（如没设显示名的会话行）
                }
                index.computeIfAbsent(entry.username(), k -> new java.util.ArrayList<>()).add(clean);
            }
        }
        if (index.isEmpty()) {
            return EMPTY;
        }
        Map<String, List<Entry>> frozen = new HashMap<>();
        index.forEach((username, list) -> frozen.put(username, List.copyOf(list)));
        return new ChatDirectory(Map.copyOf(frozen));
    }

    /**
     * 取某个会话的事实。{@code accounts} 非空时只认这些账号名下的记录（订阅写了 accounts：名字也按「这些账号
     * 眼里的」算），为 null 时哪个账号的记录都算。不在目录里的会话得到一个只有用户名的结果。
     */
    public ChatInfo lookup(String username, Set<String> accounts) {
        if (username == null) {
            return NONE;
        }
        boolean group = username.endsWith(SubscriptionFilter.GROUP_SUFFIX);
        List<Entry> entries = byUsername.get(username);
        if (entries == null) {
            return new ChatInfo(username, group, List.of(), List.of());
        }
        LinkedHashSet<String> names = new LinkedHashSet<>();
        LinkedHashSet<String> remarks = new LinkedHashSet<>();
        for (Entry entry : entries) {
            if (accounts != null && !accounts.contains(entry.account())) {
                continue;
            }
            names.addAll(entry.names());
            remarks.addAll(entry.remarks());
        }
        return new ChatInfo(username, group, List.copyOf(names), List.copyOf(remarks));
    }

    /** 目录里有名字的会话用户名（没有名字的会话不在内）。 */
    public Set<String> usernames() {
        return byUsername.keySet();
    }

    public boolean isEmpty() {
        return byUsername.isEmpty();
    }

    public int size() {
        return byUsername.size();
    }

    private static List<String> clean(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                out.add(value.trim());
            }
        }
        return out.isEmpty() ? List.of() : List.copyOf(out);
    }
}
