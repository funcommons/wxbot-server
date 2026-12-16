package com.wechat.sync.server.heartbeat.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.wechat.sync.server.account.entity.WxAccountEntity;
import com.wechat.sync.server.account.mapper.WxAccountMapper;
import com.wechat.sync.server.heartbeat.dto.HeartbeatRequest;
import com.wechat.sync.server.heartbeat.dto.HeartbeatVO;
import com.wechat.sync.server.task.service.TaskService;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * 心跳落库：更新 {@code wx_account.last_seen_at} 与客户端 / 数据源 / 接单能力观测。
 * 所有新增字段都可缺省，缺省不覆写旧值；旧 helper 的 logged_in 映射到 db_ok。
 * 在线是 account.list 读取时按 last_seen_at + 心跳间隔计算的结果，不在心跳里落一个会过期的布尔。
 * 心跳不碰 last_sync_at；最近同步仍取游标镜像。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HeartbeatService {

    private static final int NORMAL = 0;

    private final WxAccountMapper accountMapper;

    /** 10101：account 必填。public：处理器须在绑定校验（10300/10601）之前先调（次序不能反）。 */
    public String requireAccount(String account) {
        if (account == null || account.isBlank()) {
            throw new ApiException(ApiCode.PARAM_MISSING, "account 必填");
        }
        return account.trim();
    }

    /**
     * 更新活性信息并回服务器时间。
     *
     * <p>hostname / client_version 缺省时<b>不覆写</b>旧值（心跳字段全量可选，缺字段 ≠ 清字段）；
     * {@code requireRegistered} 已验过注册，这里 updated=0 只可能是并发被注销 → 10400。
     */
    public HeartbeatVO heartbeat(String account, HeartbeatRequest request) {
        OffsetDateTime now = OffsetDateTime.now();
        LambdaUpdateWrapper<WxAccountEntity> update = new LambdaUpdateWrapper<WxAccountEntity>()
                .eq(WxAccountEntity::getAccount, account)
                .eq(WxAccountEntity::getIsDeleted, NORMAL)
                .set(WxAccountEntity::getLastSeenAt, now);
        if (notBlank(request.hostname())) {
            update.set(WxAccountEntity::getHostname, request.hostname().trim());
        }
        if (notBlank(request.clientVersion())) {
            update.set(WxAccountEntity::getClientVersion, request.clientVersion().trim());
        }
        if (notBlank(request.wechatVersion())) {
            update.set(WxAccountEntity::getWechatVersion, request.wechatVersion().trim());
        }
        if (request.dbSizeBytes() != null) {
            if (request.dbSizeBytes() < 0) {
                throw invalid("db_size_bytes 必须为非负数");
            }
            update.set(WxAccountEntity::getDbSizeBytes, request.dbSizeBytes());
        }
        if (request.effectiveDbOk() != null) {
            update.set(WxAccountEntity::getDbOk, request.effectiveDbOk());
        }
        if (notBlank(request.taskMode())) {
            String mode = request.taskMode().trim().toLowerCase(Locale.ROOT);
            if (!Set.of("off", "on", "hybrid").contains(mode)) {
                throw invalid("task_mode 只允许 off/on/hybrid");
            }
            update.set(WxAccountEntity::getTaskMode, mode);
        }
        if (request.taskTypes() != null) {
            TreeSet<String> types = new TreeSet<>();
            for (String raw : request.taskTypes()) {
                String type = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
                if (!TaskService.TASK_TYPES.contains(type)) {
                    throw invalid("task_types 含未知任务类型: " + raw);
                }
                types.add(type);
            }
            update.set(WxAccountEntity::getTaskTypes, String.join(",", types));
        }
        if (request.heartbeatIntervalSeconds() != null) {
            update.set(WxAccountEntity::getHeartbeatIntervalSeconds, request.heartbeatIntervalSeconds());
        }
        int updated = accountMapper.update(null, update);
        if (updated != 1) {
            throw new ApiException(ApiCode.NOT_FOUND, "账号不存在: " + account);
        }
        // 全部运行字段都按“给了才更新”落库；重复心跳保持幂等，不在日志里输出任何令牌。
        log.info("[Heartbeat] account={} hostname={} clientVersion={} wechatVersion={} dbSizeBytes={} "
                        + "dbOk={} taskMode={} taskTypes={} heartbeatIntervalSeconds={}",
                account, request.hostname(), request.clientVersion(), request.wechatVersion(),
                request.dbSizeBytes(), request.effectiveDbOk(), request.taskMode(), request.taskTypes(),
                request.heartbeatIntervalSeconds());
        return new HeartbeatVO(now);
    }

    private ApiException invalid(String message) {
        return new ApiException(ApiCode.PARAM_FORMAT_ERROR, message);
    }

    private boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
