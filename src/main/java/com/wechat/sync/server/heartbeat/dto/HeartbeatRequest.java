package com.wechat.sync.server.heartbeat.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * {@code heartbeat.report} 的 data。字段线上为 snake_case；新增运行字段全部可选，旧 helper 报文原样兼容。
 *
 * @param account 已注册同步账号
 * @param loggedIn 旧版数据源可用标记（helper 实际传 db.ok）；dbOk 缺省时回落到它
 * @param dbOk 微信数据源是否可用；不是对微信 GUI 登录态的独立探测
 * @param taskMode 可选 off / on / hybrid（大小写不敏感，落库小写）
 * @param taskTypes 可选能力白名单；null=不声明，空数组=明确无能力
 * @param heartbeatIntervalSeconds 可选心跳间隔 5..3600，服务端据此放宽在线窗口到三个周期
 */
public record HeartbeatRequest(
        @Size(max = 64) String account,
        @Size(max = 128) String hostname,
        @Size(max = 32) String clientVersion,
        @Size(max = 32) String wechatVersion,
        Long dbSizeBytes,
        Boolean loggedIn,
        Boolean dbOk,
        @Size(max = 16) String taskMode,
        @Size(max = 6) List<@Size(max = 32) String> taskTypes,
        @Min(5) @Max(3600) Integer heartbeatIntervalSeconds) {

    /** 旧调用点 / 测试夹具的六参形态。 */
    public HeartbeatRequest(String account, String hostname, String clientVersion,
                            String wechatVersion, Long dbSizeBytes, Boolean loggedIn) {
        this(account, hostname, clientVersion, wechatVersion, dbSizeBytes, loggedIn, null, null, null, null);
    }

    public Boolean effectiveDbOk() {
        return dbOk != null ? dbOk : loggedIn;
    }
}
