package com.wechat.sync.server.account.dto;

import com.wechat.sync.server.account.entity.WxAccountEntity;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** 账号在线 / 接单展示口径：只看真实联系，不看 refresh token。 */
class AccountVOTest {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-15T12:00:00Z");

    private WxAccountEntity account() {
        WxAccountEntity e = new WxAccountEntity();
        e.setId(1L);
        e.setAccount("wxid_msge2e_presence");
        e.setWxid("wxid_msge2e_presence");
        e.setIsDeleted(0);
        return e;
    }

    @Test
    void neverSeenIsNotConfusedWithOffline() {
        AccountVO vo = AccountVO.from(account(), null, null, NOW, 90);
        assertThat(vo.online()).isFalse();
        assertThat(vo.presence()).isEqualTo("NEVER");
        assertThat(vo.taskState()).isEqualTo("UNKNOWN");
        assertThat(vo.presenceExpiresAt()).isNull();
        assertThat(vo.taskTypes()).isEmpty();
    }

    @Test
    void unfilteredTaskPullMakesAnExistingHelperOnlineAndReady() {
        WxAccountEntity e = account();
        e.setLastSeenAt(NOW.minusSeconds(10));
        e.setLastTaskPollAt(NOW.minusSeconds(5));
        e.setLastTaskPollTypes("");
        AccountVO vo = AccountVO.from(e, null, null, NOW, 90);
        assertThat(vo.online()).isTrue();
        assertThat(vo.acceptingTasks()).isTrue();
        assertThat(vo.taskState()).isEqualTo("READY");
        assertThat(vo.taskMode()).isEqualTo("on");
        assertThat(vo.taskModeObserved()).isTrue();
        assertThat(vo.taskTypes()).as("旧客户端无过滤拉取：空数组 = 全部类型").isEmpty();
        assertThat(vo.taskTypesDeclared()).isFalse();
        assertThat(vo.presenceExpiresAt()).isEqualTo(e.getLastSeenAt().plusSeconds(90));
    }

    @Test
    void hybridAndCustomTypesAreObservedWithoutHelperChanges() {
        WxAccountEntity e = account();
        e.setLastSeenAt(NOW);
        e.setLastTaskPollAt(NOW);
        e.setLastTaskPollTypes("SEND_MESSAGE,PROBE");
        AccountVO hybrid = AccountVO.from(e, null, null, NOW, 90);
        assertThat(hybrid.taskMode()).isEqualTo("hybrid");
        assertThat(hybrid.taskTypes()).containsExactly("PROBE", "SEND_MESSAGE");

        e.setLastTaskPollTypes("SYNC_MESSAGES,PROBE");
        assertThat(AccountVO.from(e, null, null, NOW, 90).taskMode()).isEqualTo("custom");
    }

    @Test
    void onlineWithoutRecentTaskPullIsIdleNotReady() {
        WxAccountEntity e = account();
        e.setLastSeenAt(NOW);
        AccountVO vo = AccountVO.from(e, null, null, NOW, 90);
        assertThat(vo.online()).isTrue();
        assertThat(vo.acceptingTasks()).isFalse();
        assertThat(vo.taskState()).isEqualTo("IDLE");

        e.setLastTaskPollAt(NOW.minusSeconds(91));
        e.setLastTaskPollTypes("");
        assertThat(AccountVO.from(e, null, null, NOW, 90).taskState()).isEqualTo("IDLE");
    }

    @Test
    void staleHeartbeatIsOfflineAndExplicitOffWinsOverOldPoll() {
        WxAccountEntity e = account();
        e.setLastSeenAt(NOW.minusSeconds(91));
        e.setLastTaskPollAt(NOW);
        AccountVO offline = AccountVO.from(e, null, null, NOW, 90);
        assertThat(offline.presence()).isEqualTo("OFFLINE");
        assertThat(offline.acceptingTasks()).isFalse();

        e.setLastSeenAt(NOW);
        e.setTaskMode("off");
        AccountVO off = AccountVO.from(e, null, null, NOW, 90);
        assertThat(off.taskState()).isEqualTo("OFF");
        assertThat(off.taskModeObserved()).isFalse();
        assertThat(off.acceptingTasks()).isFalse();
    }

    @Test
    void explicitlyEmptyDeclaredCapabilityIsNeverReadyEvenWhenItStillPolls() {
        WxAccountEntity e = account();
        e.setLastSeenAt(NOW);
        e.setLastTaskPollAt(NOW);
        e.setLastTaskPollTypes("");
        e.setTaskMode("on");
        e.setTaskTypes("");
        AccountVO vo = AccountVO.from(e, null, null, NOW, 90);
        assertThat(vo.taskTypesDeclared()).isTrue();
        assertThat(vo.taskTypes()).isEmpty();
        assertThat(vo.acceptingTasks()).isFalse();
        assertThat(vo.taskState()).isEqualTo("IDLE");
    }

    @Test
    void declaredLongHeartbeatIntervalGetsThreeFullCycles() {
        WxAccountEntity e = account();
        e.setHeartbeatIntervalSeconds(120);
        e.setLastSeenAt(NOW.minusSeconds(100));
        e.setLastTaskPollAt(NOW.minusSeconds(100));
        AccountVO vo = AccountVO.from(e, null, null, NOW, 90);
        assertThat(vo.online()).isTrue();
        assertThat(vo.acceptingTasks()).isTrue();
        assertThat(vo.presenceExpiresAt()).isEqualTo(e.getLastSeenAt().plusSeconds(360));
    }
}
