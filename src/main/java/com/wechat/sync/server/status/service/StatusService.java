package com.wechat.sync.server.status.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wechat.sync.server.account.entity.WxAccountEntity;
import com.wechat.sync.server.account.mapper.WxAccountMapper;
import com.wechat.sync.server.account.service.AccountService;
import com.wechat.sync.server.message.entity.WxIngestBatchLogEntity;
import com.wechat.sync.server.message.mapper.WxIngestBatchLogMapper;
import com.wechat.sync.server.status.dto.SubscriptionDeliveryStatsRow;
import com.wechat.sync.server.status.dto.StatusVOs;
import com.wechat.sync.server.status.dto.StatusVOs.AccountStatusVO;
import com.wechat.sync.server.status.dto.StatusVOs.BatchSummaryVO;
import com.wechat.sync.server.status.dto.StatusVOs.StatusVO;
import com.wechat.sync.server.status.dto.StatusVOs.SubscriptionDeliveryStatsVO;
import com.wechat.sync.server.status.mapper.WxStatusMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 运维观测聚合（{@code status.get}，API_DESIGN 未定义、T7 任务口径）：几次只读查询，
 * 无写路径、无事务边界（单条 SELECT 各自一致即可）。
 *
 * <p>复用 T2 的 {@link WxAccountMapper} / T4 的 {@link WxIngestBatchLogMapper}，只投影观测列；
 * 批次摘要 {@code .last("LIMIT 10")} 与 QueryService.ingestBatches 同款显式列清单纪律（不带 error 文本）。
 * 账号的最近同步时间从游标镜像取（{@link AccountService#lastSyncedTimes}），不读 wx_account 那一列。
 */
@Service
@RequiredArgsConstructor
public class StatusService {

    private static final int NORMAL = 0;
    /** recent_batches 固定取最近 10 批（T7 任务口径），Offset 分页语义请走 {@code ingest_batch.list}。 */
    private static final long RECENT_BATCHES = 10;

    private final WxStatusMapper statusMapper;
    private final WxAccountMapper accountMapper;
    private final WxIngestBatchLogMapper batchLogMapper;
    private final AccountService accountService;

    public StatusVO status() {
        List<WxAccountEntity> rows = accountMapper.selectList(new LambdaQueryWrapper<WxAccountEntity>()
                .eq(WxAccountEntity::getIsDeleted, NORMAL)
                .select(WxAccountEntity::getAccount, WxAccountEntity::getHostname,
                        WxAccountEntity::getClientVersion, WxAccountEntity::getLastSeenAt)
                .orderByAsc(WxAccountEntity::getAccount));
        Map<String, OffsetDateTime> synced =
                accountService.lastSyncedTimes(rows.stream().map(WxAccountEntity::getAccount).toList());
        List<AccountStatusVO> accounts = rows.stream()
                .map(row -> AccountStatusVO.from(row, synced.get(row.getAccount()))).toList();
        List<BatchSummaryVO> batches = batchLogMapper.selectList(
                        new LambdaQueryWrapper<WxIngestBatchLogEntity>()
                                .select(WxIngestBatchLogEntity::getId, WxIngestBatchLogEntity::getAccount,
                                        WxIngestBatchLogEntity::getBatchRef, WxIngestBatchLogEntity::getStartedAt,
                                        WxIngestBatchLogEntity::getDurationMs, WxIngestBatchLogEntity::getNMessages,
                                        WxIngestBatchLogEntity::getNInserted, WxIngestBatchLogEntity::getNMerged,
                                        WxIngestBatchLogEntity::getStatus)
                                .orderByDesc(WxIngestBatchLogEntity::getStartedAt)
                                .orderByDesc(WxIngestBatchLogEntity::getId)
                                .last("LIMIT " + RECENT_BATCHES))
                .stream().map(BatchSummaryVO::from).toList();
        SubscriptionDeliveryStatsRow stats = statusMapper.subscriptionDeliveryStats();
        return new StatusVO(accounts, statusMapper.countFbPending(), statusMapper.countSuspectDuplicate(),
                batches, SubscriptionDeliveryStatsVO.from(stats));
    }
}
