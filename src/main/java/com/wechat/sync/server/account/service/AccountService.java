package com.wechat.sync.server.account.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wechat.sync.server.account.dto.AccountRegisterRequest;
import com.wechat.sync.server.account.dto.AccountTaskStatsRow;
import com.wechat.sync.server.account.dto.AccountVO;
import com.wechat.sync.server.account.entity.WxAccountEntity;
import com.wechat.sync.server.account.mapper.WxAccountMapper;
import com.wechat.sync.server.message.mapper.WxSyncCursorMapper;
import com.wechat.sync.server.common.PageVO;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 账号注册 / 查询 / 注销（API_DESIGN §5.1、§6）。
 *
 * <p>软删语义：{@code is_deleted=1}（应用层更新，唯一索引 uk_wx_account_account 仅约束
 * {@code is_deleted=0}，故删后可重注册）；注销附带吊销该账号全部令牌。
 * 规范禁外键、无 ON DELETE CASCADE，来源行/游标/批次的关系层清理由 ingest 任务在各自表上做。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AccountService {

    /** account 形如 wxid_xxx_8316：末尾下划线后的 4 位是安装序号后缀 */
    private static final Pattern SUFFIXED_ACCOUNT = Pattern.compile("^(.+)_\\d{4}$");

    private static final int DELETED = 1;
    private static final int NORMAL = 0;

    private final WxAccountMapper accountMapper;
    private final TokenService tokenService;
    private final WxSyncCursorMapper cursorMapper;

    /** 非 final 字段注入，保留既有单测的三参构造器；单测缺省 90 秒。 */
    @Value("${wx-sync.account-online-seconds:90}")
    private int accountOnlineSeconds = 90;

    /**
     * 注册账号：预检查重 + INSERT 撞唯一索引兜底（并发下预检查不可靠——双方都可能通过
     * {@code findByAccount}，唯一索引 {@code uk_wx_account_account} 才是最终裁决；
     * 裸 {@link DuplicateKeyException} 会被全局兜底译成 500/10001，此处翻成契约码 10401）。
     * catch 只包 INSERT 一步：异常继续外抛，本事务照常整体回滚（与预检失败同语义）。
     */
    @Transactional
    public AccountVO register(AccountRegisterRequest request) {
        String account = request.account().trim();
        if (findByAccount(account) != null) {
            throw new ApiException(ApiCode.UNIQUE_CONFLICT, "账号已注册: " + account);
        }

        WxAccountEntity entity = new WxAccountEntity();
        entity.setAccount(account);
        entity.setWxid(deriveWxid(account, request.wxid()));
        entity.setIsDeleted(NORMAL);
        try {
            accountMapper.insert(entity);
        } catch (DuplicateKeyException e) {
            throw new ApiException(ApiCode.UNIQUE_CONFLICT, "账号已注册: " + account);
        }
        log.info("[Account] 注册账号 account={} id={}", account, entity.getId());
        return AccountVO.from(entity);
    }

    public AccountVO detail(String account) {
        WxAccountEntity entity = require(account);
        OffsetDateTime now = OffsetDateTime.now();
        return AccountVO.from(entity, lastSyncedTimes(List.of(account)).get(account),
                taskStats(List.of(account)).get(account), now, accountOnlineSeconds);
    }

    /** 旧契约：不带筛选，行为与 v1.2.1 相同。 */
    public PageVO<AccountVO> list(long page, long pageSize) {
        return list(page, pageSize, null, null, null);
    }

    /**
     * 账号运行列表。keyword 在全量账号范围匹配 account / wxid / hostname；online 与 acceptingTasks
     * 都由服务端时间判定，筛选发生在分页之前，绝不只筛当前页。
     * acceptingTasks=true 要求心跳与 task 流拉取都新鲜、显式模式不是 off，且没有显式声明空能力；
     * 空拉取也算拉取证据。旧客户端未声明 task_types（NULL）与显式空数组（空串）严格区分。
     */
    public PageVO<AccountVO> list(long page, long pageSize, String keyword, Boolean online, Boolean acceptingTasks) {
        PageVO.PageParams params = PageVO.clamp(page, pageSize);
        OffsetDateTime now = OffsetDateTime.now();
        LambdaQueryWrapper<WxAccountEntity> query = new LambdaQueryWrapper<WxAccountEntity>()
                .eq(WxAccountEntity::getIsDeleted, NORMAL);
        String kw = trimToNull(keyword);
        if (kw != null) {
            String pattern = "%" + escapeLike(kw) + "%";
            query.and(w -> w.apply("account ILIKE {0}", pattern)
                    .or().apply("wxid ILIKE {0}", pattern)
                    .or().apply("hostname ILIKE {0}", pattern));
        }
        if (online != null) {
            applyFresh(query, "last_seen_at", online, now);
        }
        if (acceptingTasks != null) {
            // 整个 READY 谓词取反才是“当前不可接单”：离线、off、从未拉取、拉取中断都包含。
            String ready = freshSql("last_seen_at") + " AND " + freshSql("last_task_poll_at")
                    + " AND LOWER(BTRIM(COALESCE(task_mode, ''))) <> 'off'"
                    + " AND (task_types IS NULL OR BTRIM(task_types) <> '')";
            query.apply(acceptingTasks ? ready : "NOT (" + ready + ")", now, Math.max(30, accountOnlineSeconds));
        }
        query.orderByDesc(WxAccountEntity::getId);
        Page<WxAccountEntity> result = accountMapper.selectPage(
                Page.of(params.page(), params.pageSize()), query);
        List<WxAccountEntity> records = result.getRecords();
        List<String> accounts = records.stream().map(WxAccountEntity::getAccount).toList();
        Map<String, OffsetDateTime> synced = lastSyncedTimes(accounts);
        Map<String, AccountTaskStatsRow> taskStats = taskStats(accounts);
        List<AccountVO> rows = records.stream()
                .map(e -> AccountVO.from(e, synced.get(e.getAccount()), taskStats.get(e.getAccount()),
                        now, accountOnlineSeconds)).toList();
        return PageVO.of(rows, result.getTotal(), params.page(), params.pageSize());
    }

    /** 同一套活性 SQL 供查询过滤与 AccountVO 使用：显式间隔至少给三个心跳周期。 */
    private void applyFresh(LambdaQueryWrapper<WxAccountEntity> query, String column, boolean wanted, OffsetDateTime now) {
        String condition = freshSql(column);
        query.apply(wanted ? condition : "NOT (" + condition + ")", now, Math.max(30, accountOnlineSeconds));
    }

    private static String freshSql(String column) {
        return column + " IS NOT NULL AND " + column
                + " >= {0} - make_interval(secs => GREATEST({1}, COALESCE(heartbeat_interval_seconds, 0) * 3))";
    }

    /** 当页账号的任务摘要一次取回；空页不打 wx_task。 */
    private Map<String, AccountTaskStatsRow> taskStats(Collection<String> accounts) {
        if (accounts == null || accounts.isEmpty()) {
            return Map.of();
        }
        Map<String, AccountTaskStatsRow> out = new HashMap<>();
        for (AccountTaskStatsRow row : accountMapper.selectTaskStats(accounts)) {
            if (row.account() != null) {
                out.put(row.account(), row);
            }
        }
        return out;
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 各账号的「最近同步时间」：取自游标镜像（{@code wx_sync_cursor} 每个会话分片一行，每有一批消息落库
     * 就刷新），即该账号最近一次有消息入库的时间。只靠心跳 / 关系上报不会推进——活性看 last_seen_at。
     * 没有任何游标的账号不在结果里（查不到 = null）。
     */
    public Map<String, OffsetDateTime> lastSyncedTimes(Collection<String> accounts) {
        if (accounts == null || accounts.isEmpty()) {
            return Map.of();
        }
        Map<String, OffsetDateTime> out = new HashMap<>();
        for (WxSyncCursorMapper.LastSynced row : cursorMapper.selectLastSynced(accounts)) {
            if (row.account() != null && row.lastSyncAt() != null) {
                out.put(row.account(), row.lastSyncAt());
            }
        }
        return out;
    }

    @Transactional
    public void delete(String account) {
        WxAccountEntity entity = require(account);
        int updated = accountMapper.update(null, new LambdaUpdateWrapper<WxAccountEntity>()
                .eq(WxAccountEntity::getId, entity.getId())
                .eq(WxAccountEntity::getIsDeleted, NORMAL)
                .set(WxAccountEntity::getIsDeleted, DELETED)
                .set(WxAccountEntity::getUpdatedAt, OffsetDateTime.now()));
        if (updated != 1) {
            throw new ApiException(ApiCode.STATE_CONFLICT, "账号状态已变更，删除失败: " + account);
        }
        int revoked = tokenService.revokeByAccount(account);
        log.info("[Account] 注销账号 account={} id={} revokedTokens={}", account, entity.getId(), revoked);
    }

    /** 取未删除账号，不存在 → 10400。 */
    public WxAccountEntity require(String account) {
        WxAccountEntity entity = findByAccount(account);
        if (entity == null) {
            throw new ApiException(ApiCode.NOT_FOUND, "账号不存在: " + account);
        }
        return entity;
    }

    private WxAccountEntity findByAccount(String account) {
        return accountMapper.selectOne(new LambdaQueryWrapper<WxAccountEntity>()
                .eq(WxAccountEntity::getAccount, account)
                .eq(WxAccountEntity::getIsDeleted, NORMAL)
                .last("LIMIT 1"));
    }

    /** wxid 缺省时按 schema 口径推导：剥掉 account 末尾 4 位后缀。 */
    private String deriveWxid(String account, String wxid) {
        if (wxid != null && !wxid.isBlank()) {
            return wxid.trim();
        }
        var matcher = SUFFIXED_ACCOUNT.matcher(account);
        return matcher.matches() ? matcher.group(1) : account;
    }
}
