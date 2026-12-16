package com.wechat.sync.server.subscription.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wechat.sync.server.subscription.entity.WxSubscriptionEntity;
import com.wechat.sync.server.subscription.mapper.DeliveryEnqueueRow;
import com.wechat.sync.server.subscription.mapper.WxSubscriptionMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 订阅内存匹配器（SUBSCRIPTION_DESIGN §3.3）：订阅量级 &lt;100 → 全量载入内存快照，
 * 匹配在 Java 内做 O(订阅数) 字段比较——触发在 ingest 事务内<b>零额外 DB 读</b>；
 * SQL 匹配（GIN）只在兜底补扫里用（{@code backstopEnqueue}）。
 *
 * <p><b>快照口径</b>：{@code volatile} 不可变快照<b>整体替换</b>（读无锁、刷新线程安全）。快照里有一样东西
 * 跟着订阅一起换：{@link ChatDirectory 会话名称目录}（v1.2.0，按名称 / 备注订阅会话时查的那张表）——
 * 订阅和它的名称目录永远出自同一次读取，不会出现「新条件配旧名字」。节奏：调度器 30 秒一调
 * （T10-5，本类不自带 @Scheduled），订阅增删改之后 {@link SubscriptionService} 再即时刷一次
 * （保存完马上生效，不必等下一个周期）；语义代价只剩「恰在批处理中创建的订阅对当前批不生效」
 * （§9 边界，文档明示）。{@link #refresh} 整段串行：两次刷新的读库与发布不会交错，
 * 后发布的快照一定是后读的那一份。
 * 单颗订阅 filter 解析失败只跳过该颗（log.warn），不拖垮整张快照。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SubscriptionMatcher {

    private final WxSubscriptionMapper subscriptionMapper;

    /**
     * 会话名称目录的装载（可选依赖）。<b>字段注入而非构造器注入</b>：既有单测直接 {@code new} 本类，
     * 缺省 null = 空目录（只有不靠名称 / 备注的条件能命中），构造器零变化。
     */
    @Autowired(required = false)
    private ChatDirectoryLoader directoryLoader;

    /** 当前快照（volatile 整体替换；初始空 = 未刷新前不匹配任何消息，等价「订阅未生效」）。 */
    private volatile Snapshot snapshot = Snapshot.EMPTY;

    /** 不可变快照：订阅列表 + 与它同时读出的会话名称目录。 */
    private record Snapshot(List<SnapshotSubscription> subscriptions, ChatDirectory directory) {
        static final Snapshot EMPTY = new Snapshot(List.of(), ChatDirectory.EMPTY);
    }

    /**
     * 全量刷新快照（调度器 30s 一调，订阅增删改后即时一调，IT 可直调）。
     * DB 读失败直接上抛（调度器 catch-all 记日志；快照保持上一份不动——刷新失败不空窗）。
     */
    public synchronized void refresh() {
        List<WxSubscriptionEntity> rows = subscriptionMapper.selectList(
                new LambdaQueryWrapper<WxSubscriptionEntity>()
                        .eq(WxSubscriptionEntity::getEnabled, 1)
                        .eq(WxSubscriptionEntity::getIsDeleted, 0));
        List<SnapshotSubscription> next = new ArrayList<>(rows.size());
        int skipped = 0;
        for (WxSubscriptionEntity row : rows) {
            try {
                next.add(new SnapshotSubscription(row.getId(), row.getConsumerId(),
                        SubscriptionFilter.parse(row.getFilter()),
                        row.getMaxAttempts() == null ? 8 : row.getMaxAttempts(),
                        row.getVisibleSeconds() == null ? 60 : row.getVisibleSeconds()));
            } catch (IllegalArgumentException e) {
                skipped++;                       // 坏 filter 不拖垮整张快照
                log.warn("[Subscription] 订阅 filter 解析失败，本快照周期跳过 subscription_id={}: {}",
                        row.getId(), e.getMessage());
            }
        }
        ChatDirectory directory = directoryLoader == null ? ChatDirectory.EMPTY : directoryLoader.load();
        snapshot = new Snapshot(List.copyOf(next), directory);
        log.info("[Subscription] 快照刷新完成：订阅 {} 颗（跳过坏 filter {} 颗），会话名称目录 {} 个会话",
                next.size(), skipped, directory.size());
    }

    /** 刷新一轮，失败只记日志（订阅增删改之后的即时刷新：失败不影响已提交的写入，下一个周期会再刷）。 */
    public void refreshQuietly() {
        try {
            refresh();
        } catch (RuntimeException e) {
            log.warn("[Subscription] 订阅变更后的即时刷新失败（快照保持上一份，调度器下一轮重试）: {}", e.toString());
        }
    }

    /** 当前快照大小（观测/IT 断言用）。 */
    public int snapshotSize() {
        return snapshot.subscriptions().size();
    }

    /** 当前快照里的会话名称目录（补扫与命中预览用：跟触发同一个口径）。 */
    public ChatDirectory directory() {
        return snapshot.directory();
    }

    /**
     * 内存匹配（§2.2/§3.3）：一条新消息 × 每颗快照订阅 = 至多一行投递候选。
     * {@code account} 用 ingest 自带参数比对，<b>不查来源表</b>（账号条件在 SQL 补扫侧才
     * join wx_message_source_rel）。会话范围（chats / groups / contacts）按快照里的会话名称目录判，
     * 同样不读库。返回按订阅快照携带 maxAttempts/leaseSeconds 的入队行。
     */
    public List<DeliveryEnqueueRow> match(String account, List<IncomingMessage> messages) {
        Snapshot current = snapshot;
        if (current.subscriptions().isEmpty() || messages == null || messages.isEmpty()) {
            return List.of();
        }
        List<DeliveryEnqueueRow> rows = new ArrayList<>();
        for (IncomingMessage message : messages) {
            for (SnapshotSubscription sub : current.subscriptions()) {
                if (sub.filter().matches(account, message.chatUsername(), message.senderUsername(),
                        message.typeCode(), message.body(), message.isRevoked(), current.directory())) {
                    rows.add(new DeliveryEnqueueRow(sub.subscriptionId(), sub.consumerId(),
                            message.messageId(), sub.maxAttempts(), sub.leaseSeconds()));
                }
            }
        }
        return rows;
    }

    /** 匹配器输入：仅携带判定所需字段（webhook 载荷的完整消息体由 T10-4 派发时按 id 回读）。 */
    public record IncomingMessage(long messageId, String chatUsername, String senderUsername,
                                  String typeCode, String body, boolean isRevoked) {
    }

    /** 快照元素（不可变）：订阅行 + 已解析谓词 + 入队快照参数。 */
    record SnapshotSubscription(long subscriptionId, long consumerId,
                               SubscriptionFilter.Parsed filter, int maxAttempts, int leaseSeconds) {
    }
}
