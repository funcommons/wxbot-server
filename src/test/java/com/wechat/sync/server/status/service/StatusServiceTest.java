package com.wechat.sync.server.status.service;

import com.wechat.sync.server.account.entity.WxAccountEntity;
import com.wechat.sync.server.account.mapper.WxAccountMapper;
import com.wechat.sync.server.account.service.AccountService;
import com.wechat.sync.server.message.entity.WxIngestBatchLogEntity;
import com.wechat.sync.server.message.mapper.WxIngestBatchLogMapper;
import com.wechat.sync.server.status.dto.StatusVOs;
import com.wechat.sync.server.status.dto.SubscriptionDeliveryStatsRow;
import com.wechat.sync.server.status.mapper.WxStatusMapper;
import com.wechat.sync.server.support.MpTestTables;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;

/**
 * {@code status.get} 聚合的单测：账号行的 {@code last_sync_at} 取自游标镜像（{@code accountService.lastSyncedTimes}），
 * 不是 {@code wx_account} 那一列——那一列从建表起就没有写入方，2026-12-03 与 wxbot-helper 联调时发现
 * 账号一直在同步而这里恒为 null。
 */
@ExtendWith(MockitoExtension.class)
class StatusServiceTest {

    @Mock private WxStatusMapper statusMapper;
    @Mock private WxAccountMapper accountMapper;
    @Mock private WxIngestBatchLogMapper batchLogMapper;
    @Mock private AccountService accountService;

    private StatusService service;

    @BeforeAll
    static void initTables() {
        MpTestTables.init(WxAccountEntity.class, WxIngestBatchLogEntity.class);
    }

    @BeforeEach
    void setUp() {
        service = new StatusService(statusMapper, accountMapper, batchLogMapper, accountService);
    }

    @Test
    void accountsCarryTheirLastSyncTimeFromTheCursorMirror() {
        OffsetDateTime seen = OffsetDateTime.parse("2026-12-03T02:00:00Z");
        given(accountMapper.selectList(any())).willReturn(List.of(
                account("wxid_a_0001", "host-a", seen), account("wxid_b_0002", null, seen)));
        OffsetDateTime synced = OffsetDateTime.parse("2026-12-03T01:59:59Z");
        given(accountService.lastSyncedTimes(List.of("wxid_a_0001", "wxid_b_0002")))
                .willReturn(Map.of("wxid_a_0001", synced));               // wxid_b 没有任何游标：不在结果里

        StatusVOs.StatusVO vo = service.status();

        assertThat(vo.accounts()).containsExactly(
                new StatusVOs.AccountStatusVO("wxid_a_0001", "host-a", "1.2.0", synced, seen),
                new StatusVOs.AccountStatusVO("wxid_b_0002", null, "1.2.0", null, seen));
        InOrder order = inOrder(accountMapper, accountService);
        order.verify(accountMapper).selectList(any());
        order.verify(accountService).lastSyncedTimes(List.of("wxid_a_0001", "wxid_b_0002"));
    }

    @Test
    void theCountersAndTheDeliveryStatsArePassedThrough() {
        given(accountMapper.selectList(any())).willReturn(List.of());
        OffsetDateTime delivered = OffsetDateTime.parse("2026-12-02T22:30:00Z");
        given(statusMapper.countFbPending()).willReturn(3L);
        given(statusMapper.countSuspectDuplicate()).willReturn(1L);
        given(statusMapper.subscriptionDeliveryStats())
                .willReturn(new SubscriptionDeliveryStatsRow(4, 2, 5, delivered));

        StatusVOs.StatusVO vo = service.status();

        assertThat(vo.accounts()).isEmpty();
        assertThat(vo.recentBatches()).isEmpty();
        assertThat(vo.fbPendingCount()).isEqualTo(3L);
        assertThat(vo.suspectDuplicateCount()).isEqualTo(1L);
        assertThat(vo.subscriptionDeliveries()).isEqualTo(new StatusVOs.SubscriptionDeliveryStatsVO(4, 2, 5, delivered));
        verify(accountService).lastSyncedTimes(List.of());                // 没有账号：带着空名单问一次，由它短路
    }

    private WxAccountEntity account(String account, String hostname, OffsetDateTime seen) {
        WxAccountEntity e = new WxAccountEntity();
        e.setAccount(account);
        e.setHostname(hostname);
        e.setClientVersion("1.2.0");
        e.setLastSeenAt(seen);
        return e;
    }
}
