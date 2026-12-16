package com.wechat.sync.server.account.dto;

import com.wechat.sync.server.account.entity.WxAccountEntity;

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * 账号身份 + 运行态视图。线上由 framework4j-web 转 snake_case，Long 自动转 String。
 *
 * <p>在线只看服务端收到的心跳 / 任务拉取时刻，与 refresh token 是否轮转无关。旧 helper 不声明
 * task_mode / task_types 也能用：服务端按 task 流的真实拉取观察它（无过滤=ON、只拉
 * SEND_MESSAGE/PROBE=HYBRID）；没有拉取证据时显示 IDLE，而不是猜它可接单。
 *
 * @param lastSyncAt 最近一次有消息批落库（游标镜像），不是心跳时间
 * @param presence NEVER / ONLINE / OFFLINE；online=false 时用这一项区分「从未上线」与「曾在线后离线」
 * @param taskState READY / OFF / IDLE / OFFLINE / UNKNOWN；IDLE=在线但最近没有任务拉取证据
 * @param taskMode 显式上报的小写模式；旧客户端则为观察值 on / hybrid / custom
 * @param taskModeObserved true=模式由拉取行为推断，不是客户端显式声明
 * @param taskTypes 显式能力优先，否则是最近拉取过滤器；只有「未显式声明能力 + 观察到无过滤拉取」的空数组才表示全部类型
 * @param taskTypesDeclared 是否收到过显式 task_types；true + 空数组 = 客户端明确声明无任务能力，不是全部类型
 */
public record AccountVO(
        Long id,
        String account,
        String wxid,
        String hostname,
        String clientVersion,
        OffsetDateTime lastSyncAt,
        OffsetDateTime lastSeenAt,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        boolean online,
        String presence,
        OffsetDateTime presenceExpiresAt,
        String taskState,
        boolean acceptingTasks,
        String taskMode,
        boolean taskModeObserved,
        List<String> taskTypes,
        boolean taskTypesDeclared,
        OffsetDateTime lastTaskPollAt,
        OffsetDateTime lastTaskClaimAt,
        Boolean dbOk,
        String wechatVersion,
        Long dbSizeBytes,
        Integer heartbeatIntervalSeconds,
        long pendingTasks,
        long runningTasks,
        long deadTasks) {

    private static final Set<String> HYBRID_TYPES = Set.of("SEND_MESSAGE", "PROBE");

    /** 注册等只需要身份的入口：尚未观测时在线=false、presence=NEVER，任务计数为零。 */
    public static AccountVO from(WxAccountEntity e) {
        return from(e, null, null, OffsetDateTime.now(), 90);
    }

    /** 账号列表 / 详情的完整形态：同一页共用 now，避免每行跨在线边界时口径不一。 */
    public static AccountVO from(WxAccountEntity e, OffsetDateTime lastSyncAt, AccountTaskStatsRow stats,
                                 OffsetDateTime now, int defaultOnlineSeconds) {
        int timeout = onlineTimeoutSeconds(e.getHeartbeatIntervalSeconds(), defaultOnlineSeconds);
        boolean seen = fresh(e.getLastSeenAt(), now, timeout);
        boolean never = e.getLastSeenAt() == null;
        String presence = never ? "NEVER" : seen ? "ONLINE" : "OFFLINE";

        String declaredMode = trimLower(e.getTaskMode());
        boolean observedMode = declaredMode == null && e.getLastTaskPollAt() != null;
        String mode = declaredMode != null ? declaredMode : observedMode(e.getLastTaskPollTypes(), observedMode);
        String effectiveTypes = e.getTaskTypes() != null ? e.getTaskTypes() : e.getLastTaskPollTypes();
        List<String> types = csv(effectiveTypes);
        boolean typesDeclared = e.getTaskTypes() != null;
        boolean noDeclaredCapability = typesDeclared && types.isEmpty();
        boolean pollFresh = fresh(e.getLastTaskPollAt(), now, timeout);
        boolean accepting = seen && pollFresh && !"off".equals(mode) && !noDeclaredCapability;
        String taskState = never ? "UNKNOWN" : !seen ? "OFFLINE"
                : "off".equals(mode) ? "OFF" : accepting ? "READY" : "IDLE";

        AccountTaskStatsRow taskStats = stats == null ? AccountTaskStatsRow.empty(e.getAccount()) : stats;
        return new AccountVO(e.getId(), e.getAccount(), e.getWxid(), e.getHostname(), e.getClientVersion(),
                lastSyncAt, e.getLastSeenAt(), e.getCreatedAt(), e.getUpdatedAt(),
                seen, presence, e.getLastSeenAt() == null ? null : e.getLastSeenAt().plusSeconds(timeout),
                taskState, accepting, mode, observedMode, types, typesDeclared,
                e.getLastTaskPollAt(), e.getLastTaskClaimAt(), e.getDbOk(), e.getWechatVersion(),
                e.getDbSizeBytes(), e.getHeartbeatIntervalSeconds(), taskStats.pending(), taskStats.running(),
                taskStats.dead());
    }

    /** 显式声明的间隔给三个心跳周期；缺省兼容旧 helper 的 10 秒节拍，90 秒无联系才离线。 */
    static int onlineTimeoutSeconds(Integer intervalSeconds, int defaultOnlineSeconds) {
        int fallback = Math.max(30, defaultOnlineSeconds);
        if (intervalSeconds == null) {
            return fallback;
        }
        long observed = Math.max(30L, intervalSeconds * 3L);
        return (int) Math.min(Integer.MAX_VALUE, Math.max(fallback, observed));
    }

    private static boolean fresh(OffsetDateTime at, OffsetDateTime now, int timeoutSeconds) {
        return at != null && !at.isBefore(now.minusSeconds(timeoutSeconds));
    }

    /** 旧客户端的最近一次拉取过滤：无过滤=on；SEND_MESSAGE/PROBE=hybrid；其它组合=custom。 */
    private static String observedMode(String pollTypes, boolean observed) {
        if (!observed) {
            return null;
        }
        if (pollTypes == null || pollTypes.isBlank()) {
            return "on";
        }
        return new TreeSet<>(csv(pollTypes)).equals(new TreeSet<>(HYBRID_TYPES)) ? "hybrid" : "custom";
    }

    private static List<String> csv(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty()).distinct().sorted().toList();
    }

    private static String trimLower(String value) {
        return value == null || value.isBlank() ? null : value.trim().toLowerCase(Locale.ROOT);
    }
}
