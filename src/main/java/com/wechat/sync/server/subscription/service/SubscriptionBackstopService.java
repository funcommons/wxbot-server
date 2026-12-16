package com.wechat.sync.server.subscription.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wechat.sync.server.message.entity.WxMessageEntity;
import com.wechat.sync.server.message.mapper.WxMessageMapper;
import com.wechat.sync.server.subscription.entity.WxSubDeliveryCursorEntity;
import com.wechat.sync.server.subscription.mapper.DeliveryEnqueueRow;
import com.wechat.sync.server.subscription.mapper.ScopeBackstopRow;
import com.wechat.sync.server.subscription.mapper.WxSubDeliveryCursorMapper;
import com.wechat.sync.server.subscription.mapper.WxSubscriptionDeliveryMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 漏匹配补扫（SUBSCRIPTION_DESIGN §3.2，保险带不是主路径）：同事务钩子已做到零丢失，
 * 补扫只覆盖三类残余——匹配器快照延迟边缘（订阅恰在批处理中创建）/ 未来重构把钩子拆出事务 /
 * 人工数据修复产生的「无钩子消息」。另有一类只在带会话范围条件的订阅上出现（v1.2.0）：快照刷新前
 * 改了通讯录里的名字（钩子还拿着旧名字），或订阅改了条件后快照还没换——这些都落在「快照延迟边缘」里，
 * 由同一个窗口兜住。
 *
 * <p>节奏（T10-5 调度）：60s 一轮、按 id 游标、10 分钟窗；一轮分两段：
 * <ol>
 *   <li>{@code backstopEnqueue} 一条语句——不带会话范围条件的订阅，各键全在 SQL 里判（含账号 EXISTS
 *       wx_message_source_rel / GIN filter），直接 INSERT … ON CONFLICT；</li>
 *   <li>{@code selectScopeBackstopCandidates} → Java 判会话范围 → 批量入队——带 {@code groups} /
 *       {@code contacts} 的订阅：其余各键 SQL 判，范围对着匹配器快照里的 {@link ChatDirectory} 判
 *       （与触发钩子同一份 {@code SubscriptionFilter} 谓词、同一份名称目录，两条路径口径不会漂）。</li>
 * </ol>
 * 两段的入队都与触发钩子并发 / 重放无害（ON CONFLICT）。
 *
 * <p>事务边界：各步单语句、<b>不包整体事务</b>——入队与水位推进都幂等（ON CONFLICT +
 * GREATEST），中断后下一轮重扫同一窗口自动收敛；入队成功而水位未推进的最坏代价是重复扫描
 * （零副作用）。第二段「查候选 → 判 → 插」中途抛异常则整轮在推水位之前中止，下一轮重扫同一窗口（自愈）；
 * 一颗坏订阅只是它自己被跳过，不会卡住全局水位。真正补不回的只有一种：消息入库后的那一轮补扫时
 * 会话名称目录里还没有这个会话（通讯录还没同步到），之后通讯录到了也不再重判这段窗口——按名称订阅
 * 「通讯录里还没有的新会话」，它最早的那几条消息可能漏；按会话 ID 订阅没有这个问题（§9 边界，文档明示）。
 * 调度器（T10-5）负责 catch-all。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SubscriptionBackstopService {

    /** 游标域（§2.4：现阶段固定单行 global） */
    public static final String SCOPE_GLOBAL = "global";

    /** 补扫窗口缺省 600s（10 分钟；keyword 无索引但窗口内消息量可忽略，§3.2） */
    public static final int DEFAULT_WINDOW_SECONDS = 600;

    /** 第二段批量入队的分块上限（多行 VALUES 一条语句的上限，同 ingest 侧的 IN 分块口径） */
    private static final int ENQUEUE_CHUNK = 500;

    private final WxSubDeliveryCursorMapper cursorMapper;
    private final WxSubscriptionDeliveryMapper deliveryMapper;
    private final WxMessageMapper messageMapper;

    /**
     * 匹配器快照（第二段取会话名称目录用；可选依赖）。<b>字段注入而非构造器注入</b>：既有单测直接
     * {@code new} 本类（三参构造器），缺省 null = 空目录，按名称 / 备注的条件不命中、其余照常。
     */
    @Autowired(required = false)
    private SubscriptionMatcher matcher;

    /** 缺省窗口补扫（T10-5 调度入口）。 */
    public int runBackstop() {
        return runBackstop(DEFAULT_WINDOW_SECONDS);
    }

    /**
     * 一轮补扫：读水位（无行视 0）→ 窗口入队（两段）→ 水位推进到<b>窗口内</b> max(wx_message.id)（GREATEST 防回退）。
     *
     * <p>P1 审查修订：推进目标从全局 max 改为窗口内 max——backstopEnqueue 只补
     * {@code created_at > now()-window} 的窗内消息，若水位按全局 max 推进，调度停摆超过窗口
     * 而 ingest 持续时，窗与旧水位之间的缺口消息会被永久跳过。水位只认「已补窗内最大 id」，
     * 缺口逐轮追赶（每轮只推进到本轮实际覆盖的 max(id)，停摆期积压分多轮补齐）。
     *
     * @return 本轮实际新入队投递行数（0 = 无漏）
     */
    public int runBackstop(int windowSeconds) {
        long highWater = readHighWater();
        int enqueued = deliveryMapper.backstopEnqueue(highWater, windowSeconds);
        enqueued += enqueueScopeMatches(highWater, windowSeconds);
        long maxMessageId = readMaxMessageId(windowSeconds);
        if (maxMessageId > highWater) {
            cursorMapper.upsertGlobalCursor(SCOPE_GLOBAL, maxMessageId);
        }
        if (enqueued > 0 || log.isDebugEnabled()) {
            log.info("[Subscription] 补扫一轮：水位 {} → 窗口内 max(id) {}，入队 {} 行",
                    highWater, maxMessageId, enqueued);
        }
        return enqueued;
    }

    /**
     * 第二段：带会话范围条件的订阅 × 窗内新消息，范围在内存里判，命中的批量入队。返回实际新插入行数。
     * 单颗订阅的 filter 解析失败只跳过这一颗（与快照刷新同一口径：坏订阅等价于不存在），不拖垮本轮。
     */
    private int enqueueScopeMatches(long highWater, int windowSeconds) {
        List<ScopeBackstopRow> candidates = deliveryMapper.selectScopeBackstopCandidates(highWater, windowSeconds);
        if (candidates.isEmpty()) {
            return 0;
        }
        ChatDirectory directory = matcher == null ? ChatDirectory.EMPTY : matcher.directory();
        Map<Long, SubscriptionFilter.Parsed> predicates = new HashMap<>();
        List<DeliveryEnqueueRow> hits = new ArrayList<>();
        for (ScopeBackstopRow row : candidates) {
            SubscriptionFilter.Parsed filter;
            try {
                filter = predicates.computeIfAbsent(row.getSubscriptionId(),
                        id -> SubscriptionFilter.parse(row.getFilterJson()));
            } catch (IllegalArgumentException e) {
                log.warn("[Subscription] 补扫：订阅 filter 解析失败，跳过 subscription_id={}: {}",
                        row.getSubscriptionId(), e.getMessage());
                continue;
            }
            if (filter.scopeMatch(row.getChatUsername(), directory) != null) {
                hits.add(new DeliveryEnqueueRow(row.getSubscriptionId(), row.getConsumerId(),
                        row.getMessageId(), row.getMaxAttempts(), row.getLeaseSeconds()));
            }
        }
        int inserted = 0;
        for (int i = 0; i < hits.size(); i += ENQUEUE_CHUNK) {
            // 带 RETURNING 的批量插入：返回的正是实际新插入的行（撞 uk 被跳过的不出现）
            inserted += deliveryMapper.enqueueBatchReturning(
                    hits.subList(i, Math.min(hits.size(), i + ENQUEUE_CHUNK))).size();
        }
        return inserted;
    }

    /** 读全局水位（无行视 0；scope='global' 单行行式，§2.4）。 */
    private long readHighWater() {
        WxSubDeliveryCursorEntity row = cursorMapper.selectOne(
                new LambdaQueryWrapper<WxSubDeliveryCursorEntity>()
                        .eq(WxSubDeliveryCursorEntity::getScope, SCOPE_GLOBAL)
                        .last("LIMIT 1"));
        return row == null || row.getLastMessageId() == null ? 0L : row.getLastMessageId();
    }

    /**
     * 本轮水位目标 = 补扫窗口内 max(wx_message.id)（与 {@code backstopEnqueue} 同一 DB now() 窗口
     * 表达式，杜绝双钟偏差；空窗返回 0 不推进）。窗口边界消息语义：created_at &gt; now()-window 的
     * max id 必然 ≥ 任何窗内已入队 id。
     */
    private long readMaxMessageId(int windowSeconds) {
        WxMessageEntity last = messageMapper.selectOne(new LambdaQueryWrapper<WxMessageEntity>()
                .select(WxMessageEntity::getId)
                .apply("created_at > now() - ({0} * interval '1 second')", windowSeconds)
                .orderByDesc(WxMessageEntity::getId)
                .last("LIMIT 1"));
        return last == null || last.getId() == null ? 0L : last.getId();
    }
}
