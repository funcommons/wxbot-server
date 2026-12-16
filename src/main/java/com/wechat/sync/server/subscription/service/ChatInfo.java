package com.wechat.sync.server.subscription.service;

import java.util.List;

/**
 * 一个会话在匹配时的事实：用户名、是不是群、叫得出口的名字、备注（SUBSCRIPTION_DESIGN §2.2 会话范围）。
 * 由 {@link ChatDirectory#lookup} 按订阅的账号条件裁出来，不可变。
 *
 * @param username 会话用户名（私聊是对方 wxid，群是 xxx@chatroom）；消息没有会话名时为 null
 * @param group    是不是群聊（用户名以 {@code @chatroom} 结尾，口径同 ingest 的 is_group）
 * @param names    昵称 / 群名 / 会话显示名，去重保序；通讯录里没有这个会话时是空表
 * @param remarks  备注的各个取值（同一会话在多个账号下可能各有一条），去重保序
 */
public record ChatInfo(String username, boolean group, List<String> names, List<String> remarks) {

    /** 只知道用户名（没查名称目录）：按名称 / 备注的条件对它一律不命中。 */
    public static ChatInfo of(String username) {
        return username == null ? ChatDirectory.NONE
                : new ChatInfo(username, username.endsWith(SubscriptionFilter.GROUP_SUFFIX), List.of(), List.of());
    }

    /** 给人看 / 给管理台显示的名字：备注 → 第一个名字 → 用户名。 */
    public String displayName() {
        if (!remarks.isEmpty()) {
            return remarks.get(0);
        }
        return names.isEmpty() ? username : names.get(0);
    }
}
