package com.wechat.sync.server.account.dto;

/**
 * 账号页的任务队列摘要（按 account 一次 GROUP BY，不在页面行上逐个查）。
 * running = DISPATCHED + RUNNING（已经离开待派队列、由客户端持有或在执行）；dead 是留痕的死信行数。
 */
public record AccountTaskStatsRow(String account, long pending, long running, long dead) {
    public static AccountTaskStatsRow empty(String account) {
        return new AccountTaskStatsRow(account, 0, 0, 0);
    }
}
