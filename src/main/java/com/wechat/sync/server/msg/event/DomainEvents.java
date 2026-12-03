package com.wechat.sync.server.msg.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.msg.event.entity.WxEventLogEntity;
import com.wechat.sync.server.msg.event.mapper.WxEventLogMapper;
import com.wechat.sync.server.msg.pull.PullWaiter;
import com.wechat.sync.server.subscription.service.DeliveryVOs;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 领域事件出口（事务性发件箱）：把「消息入库 / 任务状态变化 / 投递状态变化」写进事件表，
 * 并在事务提交后唤醒相关主体的长轮询。三种事件见 MESSAGE_API_DESIGN §5.5。
 *
 * <p>业务 Service 通过可选依赖调用（{@code @Autowired(required = false)}，与
 * {@code MessagesIngestService.subscriptionTrigger} 同款——既有单测直接 {@code new} 出来的
 * Service 没有本组件，零行为变化）：
 * <ul>
 *   <li>{@link #tasksChanged} / {@link #deliveriesChanged}：落 {@code task.changed} /
 *       {@code delivery.changed}；回到 PENDING 的顺带唤醒该账号 / 消费者的租约型流；</li>
 *   <li>{@link #messagesCreated}：只对新鲜消息落 {@code message.created}。</li>
 * </ul>
 *
 * <p><b>事务与顺序</b>：落事件用 {@code PROPAGATION_NESTED}——在业务事务内就是「同事务
 * 的保存点」，事件与业务写入一起提交（不丢事件）；万一落事件失败，只回滚到保存点，
 * 不拖垮业务事务（PG 事务一旦出错即中止，没有保存点的话业务提交也会失败）。
 * 落事件前先取事务级 advisory lock，持有到外层事务提交，保证 id 序 = 提交序
 * （否则读端 {@code id > cursor} 会越过一个尚未提交的小 id，造成漏事件）。
 *
 * <p><b>失败口径</b>：事件流是通知能力，任何失败只记 warn，绝不向业务调用方抛出。
 */
@Slf4j
@Component
public class DomainEvents {

    /** advisory lock 常量键（任意固定 bigint；同库内不要与其它用途撞键）。 */
    public static final long ORDER_LOCK_KEY = 72351001L;

    private static final String ST_PENDING = "PENDING";

    /**
     * 任务状态变化。
     *
     * @param taskId   任务 id
     * @param account  归属账号（任务流按它唤醒）
     * @param taskType 任务类型
     * @param status   变化后的状态
     * @param attempts 变化后的尝试次数
     */
    public record TaskChange(Long taskId, String account, String taskType, String status, Integer attempts) {
    }

    /**
     * 投递状态变化。
     *
     * @param deliveryId    投递 id
     * @param subscriptionId 订阅 id
     * @param consumerId    消费者 id（投递流按它唤醒）
     * @param status        变化后的状态
     * @param attempt       变化后的尝试次数
     */
    public record DeliveryChange(Long deliveryId, Long subscriptionId, Long consumerId, String status,
                                 Integer attempt) {
    }

    private final WxEventLogMapper eventLogMapper;
    private final MessageSummaries messageSummaries;
    private final PullWaiter pullWaiter;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate nested;

    public DomainEvents(WxEventLogMapper eventLogMapper, MessageSummaries messageSummaries, PullWaiter pullWaiter,
                        ObjectMapper objectMapper, PlatformTransactionManager transactionManager) {
        this.eventLogMapper = eventLogMapper;
        this.messageSummaries = messageSummaries;
        this.pullWaiter = pullWaiter;
        this.objectMapper = objectMapper;
        this.nested = new TransactionTemplate(transactionManager);
        this.nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    // ------------------------------------------------------------------ task.changed

    /** 单个任务的状态变化。 */
    public void taskChanged(Long taskId, String account, String taskType, String status, Integer attempts) {
        if (taskId != null) {
            tasksChanged(List.of(new TaskChange(taskId, account, taskType, status, attempts)));
        }
    }

    /** 一批任务的状态变化（同一事务内多处变化时合并成一次落盘）。 */
    public void tasksChanged(Collection<TaskChange> changes) {
        if (changes == null || changes.isEmpty()) {
            return;
        }
        List<WxEventLogEntity> events = new ArrayList<>(changes.size());
        Set<String> readyAccounts = new LinkedHashSet<>();
        for (TaskChange change : changes) {
            if (change == null || change.taskId() == null) {
                continue;
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("task_id", String.valueOf(change.taskId()));
            data.put("account", change.account());
            data.put("task_type", change.taskType());
            data.put("status", change.status());
            data.put("attempts", change.attempts());
            events.add(event(MessageType.TASK_CHANGED, data));
            if (ST_PENDING.equals(change.status()) && change.account() != null) {
                readyAccounts.add(change.account());     // 回队 / 新建：该账号的任务流现在有货
            }
        }
        publish(events);
        for (String account : readyAccounts) {
            pullWaiter.signal(PullWaiter.taskKey(account));
        }
    }

    // ------------------------------------------------------------------ delivery.changed

    /** 单条投递的状态变化。 */
    public void deliveryChanged(Long deliveryId, Long subscriptionId, Long consumerId, String status,
                                Integer attempt) {
        if (deliveryId != null) {
            deliveriesChanged(List.of(new DeliveryChange(deliveryId, subscriptionId, consumerId, status, attempt)));
        }
    }

    /** 一批投递的状态变化。 */
    public void deliveriesChanged(Collection<DeliveryChange> changes) {
        if (changes == null || changes.isEmpty()) {
            return;
        }
        List<WxEventLogEntity> events = new ArrayList<>(changes.size());
        Set<Long> readyConsumers = new LinkedHashSet<>();
        for (DeliveryChange change : changes) {
            if (change == null || change.deliveryId() == null) {
                continue;
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("delivery_id", String.valueOf(change.deliveryId()));
            data.put("subscription_id", change.subscriptionId() == null ? null : String.valueOf(change.subscriptionId()));
            data.put("status", change.status());
            data.put("attempt", change.attempt());
            events.add(event(MessageType.DELIVERY_CHANGED, data));
            if (ST_PENDING.equals(change.status()) && change.consumerId() != null) {
                readyConsumers.add(change.consumerId());
            }
        }
        publish(events);
        for (Long consumerId : readyConsumers) {
            pullWaiter.signal(PullWaiter.deliveryKey(consumerId));
        }
    }

    // ------------------------------------------------------------------ message.created

    /** 一批新入库的消息（仅 {@code action=inserted} 的）；历史回填（create_time 偏旧）不产生事件。 */
    public void messagesCreated(Collection<Long> insertedMessageIds) {
        if (insertedMessageIds == null || insertedMessageIds.isEmpty()) {
            return;
        }
        List<WxEventLogEntity> events = new ArrayList<>();
        for (DeliveryVOs.DeliveryMessageVO summary : messageSummaries.fresh(insertedMessageIds)) {
            events.add(event(MessageType.MESSAGE_CREATED, summary));
        }
        publish(events);
    }

    // ------------------------------------------------------------------ 内部

    private WxEventLogEntity event(String type, Object payload) {
        WxEventLogEntity row = new WxEventLogEntity();
        row.setEventType(type);
        row.setData(toJson(payload));
        return row;
    }

    private String toJson(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("事件载荷序列化失败: " + e, e);
        }
    }

    /** 落盘（取号锁 + 批量插入，同事务），随后登记「提交后唤醒事件流」。 */
    private void publish(List<WxEventLogEntity> events) {
        if (events.isEmpty()) {
            return;
        }
        try {
            nested.executeWithoutResult(tx -> {
                eventLogMapper.acquireOrderLock(ORDER_LOCK_KEY);
                eventLogMapper.insertBatch(events);
            });
        } catch (RuntimeException e) {
            log.warn("[Event] 事件落盘失败（不影响业务；实时刷新缺失，数据以下一次查询为准）: {}", e.toString());
        }
        pullWaiter.signal(PullWaiter.EVENT_KEY);
    }
}
