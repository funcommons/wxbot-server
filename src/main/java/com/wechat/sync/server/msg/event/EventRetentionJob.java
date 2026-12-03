package com.wechat.sync.server.msg.event;

import com.wechat.sync.server.msg.MessageProperties;
import com.wechat.sync.server.msg.event.mapper.WxEventLogMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.OffsetDateTime;

/**
 * 事件表保留期清理（MESSAGE_API_DESIGN §6.2 规则 5：{@code event} 流只保留最近若干天）。
 *
 * <p>每日一次、分批删除（每批 {@value #BATCH} 行，避免长事务与大锁）；游标早于保留期的客户端
 * 会收到 10402，由它不带游标重新拉取并对账。开关与节拍口径同任务 / 订阅域的调度接线：
 * {@code wx-sync.scheduling.enabled=false} 时本类不装配（测试上下文）。
 */
@Slf4j
@Configuration
@ConditionalOnProperty(name = "wx-sync.scheduling.enabled", havingValue = "true", matchIfMissing = true)
@EnableScheduling
@RequiredArgsConstructor
public class EventRetentionJob {

    /** 单批删除行数。 */
    static final int BATCH = 10_000;

    /** 单轮最多删的批数（防保留期配置突变时一轮删到天荒地老；剩余的留给下一天）。 */
    static final int MAX_ROUNDS = 50;

    private final WxEventLogMapper eventLogMapper;
    private final MessageProperties properties;

    /** 每日 03:17 清理（错开任务物化与订阅清理的高频拨轮）。 */
    @Scheduled(cron = "0 17 3 * * *")
    public void purge() {
        try {
            int retentionDays = Math.max(1, properties.getEvent().getRetentionDays());
            OffsetDateTime before = OffsetDateTime.now().minusDays(retentionDays);
            int total = 0;
            for (int i = 0; i < MAX_ROUNDS; i++) {
                int deleted = eventLogMapper.deleteOlderThan(before, BATCH);
                total += deleted;
                if (deleted < BATCH) {
                    break;
                }
            }
            if (total > 0) {
                log.info("[Event] 事件保留期清理 days={} deleted={}", retentionDays, total);
            }
        } catch (Exception e) {
            log.warn("[Event] 事件保留期清理失败（下个周期重试）: {}", e.getMessage());
        }
    }
}
