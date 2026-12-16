package com.wechat.sync.server.subscription.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wechat.sync.server.common.PageVO;
import com.wechat.sync.server.common.WxErrorCode;
import com.wechat.sync.server.subscription.entity.WxConsumerEntity;
import com.wechat.sync.server.subscription.entity.WxSubscriptionEntity;
import com.wechat.sync.server.subscription.mapper.WxConsumerMapper;
import com.wechat.sync.server.subscription.mapper.WxSubscriptionDeliveryMapper;
import com.wechat.sync.server.subscription.mapper.WxSubscriptionMapper;
import com.wechat.sync.server.subscription.webhook.WebhookUrlValidator;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 订阅 CRUD（SUBSCRIPTION_DESIGN §2.2/§9）：filter 校验/规范化/hash、重复订阅幂等、软删。
 *
 * <p><b>防重复订阅（API 层闸门）</b>：{@code uk(consumer_id, filter_hash)}（部分唯一，软删行除外）——
 * 同 consumer 同条件重复 POST <b>不报错</b>，返回既有行 + {@code already_exists=true}；
 * 「先查后插」竞态由 INSERT 撞 {@link DuplicateKeyException} 后复查兜底（AccountService 10401 先例）。
 * 队列层闸门是投递行的 {@code uk(subscription_id, message_id)}（触发/补扫两侧 ON CONFLICT）。
 *
 * <p><b>filter 可改（v1.2.0）</b>：{@code subscription.update} 带上 {@code filter} 就是改条件（连同 name /
 * delivery_mode 一起，管理台的「编辑订阅」走这里）。改条件 = 原地换 filter 与 filter_hash，订阅 id 不变、
 * 已入队的投递行不动（它们是按旧条件合法入队的，照常投递），之后入库的消息按新条件匹配；快照在写入后
 * 即时刷新一次，不用等下一个周期。唯一性照样由那把 uk 守着：新条件与本消费者另一棵未删订阅的条件相同
 * （hash 相同）→ 10401，不改；与自己当前条件相同 → 不动 filter 列。
 * v1.1 及以前「改条件 = 删旧建新」的口径到此作废。
 *
 * <p><b>边界（§9，文档明示）</b>：订阅只管创建之后，<b>无回填</b>——条件订阅从创建时刻起生效
 * （匹配器快照；保存后即时刷新，最迟一个周期），历史消息走查询 API。改条件同理，不回填也不撤回。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SubscriptionService {

    /** delivery_mode / order_mode 闭集 */
    private static final Set<String> DELIVERY_MODES = Set.of("POLL", "WEBHOOK");
    private static final Set<String> ORDER_MODES = Set.of("PARALLEL", "STRICT_FIFO");

    /** 数值参数界（缺省=设计 §2.2 缺省列；越界 10102，照任务域 max_attempts 口径） */
    private static final int DEFAULT_VISIBLE_SECONDS = 60;
    private static final int DEFAULT_MAX_ATTEMPTS = 8;
    private static final int DEFAULT_BACKOFF_BASE_SECONDS = 30;
    private static final int VISIBLE_SECONDS_MAX = 86400;
    private static final int MAX_ATTEMPTS_MAX = 100;
    private static final int BACKOFF_BASE_MAX = 3600;
    private static final int WEBHOOK_URL_MAX = 512;
    /** name 列宽（wx_subscription.name VARCHAR(64)） */
    private static final int NAME_MAX = 64;

    private static final String MODE_POLL = "POLL";
    private static final String MODE_WEBHOOK = "WEBHOOK";

    private final WxSubscriptionMapper subscriptionMapper;
    private final WxConsumerMapper consumerMapper;
    /** 删除订阅的级联清队（v1.2.1）用；照 {@link SubscriptionBackstopService} 的先例直接注入 mapper */
    private final WxSubscriptionDeliveryMapper deliveryMapper;

    /**
     * 匹配器快照（增删改之后即时刷新；可选依赖）。<b>字段注入而非构造器注入</b>：既有单测直接
     * {@code new} 本类（两参构造器），缺省 null = 不刷新（调度器每 30 秒刷一次，语义不变）。
     */
    @Autowired(required = false)
    private SubscriptionMatcher matcher;

    // ==================== create ====================

    /**
     * 创建订阅（重复条件幂等返回既有行）。filter 走 {@link SubscriptionFilter#normalize} 校验 +
     * 规范化（非法 10604），hash=规范形 JSON sha256；参数校验（枚举 / 越界 / 名称超长）10102，消费者缺失 10605。
     */
    public CreateResult create(CreateCommand cmd) {
        requireConsumer(cmd.consumerId());
        validateWebhookUrlForIngest(cmd.consumerId(), cmd.deliveryMode(), cmd.webhookUrl());
        String name = optionalName(cmd.name());

        Map<String, Object> normalized = SubscriptionFilter.normalize(cmd.filter());
        String filterJson = SubscriptionFilter.toJson(normalized);
        String filterHash = SubscriptionFilter.sha256Hex(filterJson);

        WxSubscriptionEntity existing = selectActive(cmd.consumerId(), filterHash);
        if (existing != null) {
            return new CreateResult(existing, true);      // 重复订阅不报错（§2.2 API 层闸门）
        }

        WxSubscriptionEntity row = new WxSubscriptionEntity();
        row.setConsumerId(cmd.consumerId());
        row.setName(name);
        row.setFilter(filterJson);
        row.setFilterHash(filterHash);
        row.setDeliveryMode(normalizeMode(cmd.deliveryMode(), DELIVERY_MODES, MODE_POLL, "delivery_mode"));
        row.setWebhookUrl(requireWebhookUrl(cmd.webhookUrl()));
        row.setOrderMode(normalizeMode(cmd.orderMode(), ORDER_MODES, "PARALLEL", "order_mode"));
        row.setVisibleSeconds(requireRange(cmd.visibleSeconds(), DEFAULT_VISIBLE_SECONDS,
                1, VISIBLE_SECONDS_MAX, "visible_seconds"));
        row.setMaxAttempts(requireRange(cmd.maxAttempts(), DEFAULT_MAX_ATTEMPTS,
                1, MAX_ATTEMPTS_MAX, "max_attempts"));
        row.setBackoffBaseSeconds(requireRange(cmd.backoffBaseSeconds(), DEFAULT_BACKOFF_BASE_SECONDS,
                1, BACKOFF_BASE_MAX, "backoff_base_seconds"));
        row.setEnabled(1);
        row.setIsDeleted(0);
        try {
            subscriptionMapper.insert(row);
        } catch (DuplicateKeyException e) {
            // 并发同条件创建：撞 uk(consumer_id, filter_hash) → 复查既有行（幂等语义不变）
            WxSubscriptionEntity winner = selectActive(cmd.consumerId(), filterHash);
            if (winner == null) {
                throw e;
            }
            return new CreateResult(winner, true);
        }
        log.info("[Subscription] 创建订阅 id={} consumer={} mode={} hash={} filter={}",
                row.getId(), cmd.consumerId(), row.getDeliveryMode(), filterHash, filterJson);
        refreshSnapshot();
        return new CreateResult(row, false);
    }

    // ==================== update / delete / get / list ====================

    /**
     * 部分更新（至少一键，否则 10101 照任务域口径）。null / 缺键 = 该字段不改：
     * <ul>
     *   <li>{@code name}：改名称；空串 = 清掉名称；</li>
     *   <li>{@code filter}：改条件（类 javadoc；与本消费者另一棵订阅条件相同 → 10401）；</li>
     *   <li>{@code deliveryMode}：换投递形式，换成 WEBHOOK 时回调地址要能解析出来并通过 SSRF 闸；</li>
     *   <li>{@code webhookUrl}：换订阅级回调地址；<b>空串 = 清掉订阅级地址、回落消费者的地址</b>（v1.2.0；
     *       此前空串等于没给，编辑表单里把地址删掉保存后旧地址还在）；回落到的消费者地址同样补过一次闸；</li>
     *   <li>其余的修改（停用 / 改名 / 改条件 / 调数值）不碰生效地址，也就不过闸；</li>
     *   <li>其余（enabled / orderMode / 三个数值）与 v1.1 相同——enabled=0 与 delete
     *       语义不同，前者只是停投，行仍可再启。</li>
     * </ul>
     */
    public WxSubscriptionEntity update(long subscriptionId, UpdateCommand cmd) {
        WxSubscriptionEntity row = requireSubscription(subscriptionId);
        if (cmd == null || (cmd.enabled() == null && cmd.name() == null && cmd.filter() == null
                && trimToNull(cmd.deliveryMode()) == null && cmd.webhookUrl() == null
                && trimToNull(cmd.orderMode()) == null && cmd.visibleSeconds() == null
                && cmd.maxAttempts() == null && cmd.backoffBaseSeconds() == null)) {
            throw new ApiException(ApiCode.PARAM_MISSING, "至少提供一个可更新字段");
        }
        // ---- 先算清改完之后的样子（名称 / 条件 / 投递形式 / 回调地址），再落一条 UPDATE
        String name = cmd.name() == null ? row.getName() : optionalName(cmd.name());
        String mode = trimToNull(cmd.deliveryMode());
        String deliveryMode = mode == null ? row.getDeliveryMode()
                : normalizeMode(mode, DELIVERY_MODES, null, "delivery_mode");
        String givenUrl = trimToNull(cmd.webhookUrl());
        boolean clearUrl = cmd.webhookUrl() != null && givenUrl == null;     // 显式给了空串 = 清掉订阅级地址
        String webhookUrl = clearUrl ? null : givenUrl == null ? row.getWebhookUrl() : requireWebhookUrl(givenUrl);
        if (givenUrl != null) {
            WebhookUrlValidator.validate(webhookUrl);     // 与 v1.1 相同：给了地址就过 SSRF 闸（§5.4 录入闸）
        }
        // 生效地址这一刻才换成消费者的地址的，只有两种修改（§2.2 订阅级覆盖消费者级）：投递形式换成 WEBHOOK、
        // 订阅级地址被清掉——这两种才补过一次闸。停用 / 改名 / 改条件 / 调数值不碰地址，不再过闸：
        // 闸里有 DNS 解析，内网域名解析不出来的时候，这条订阅至少还得停得掉
        boolean startsInheriting = (mode != null && MODE_WEBHOOK.equals(deliveryMode) && !MODE_WEBHOOK.equals(row.getDeliveryMode()))
                || (clearUrl && row.getWebhookUrl() != null);
        if (startsInheriting && MODE_WEBHOOK.equals(deliveryMode) && webhookUrl == null) {
            String effective = consumerWebhookUrl(row.getConsumerId());
            if (effective != null) {
                WebhookUrlValidator.validate(effective);
            }
        }
        String filterJson = null;
        String filterHash = null;
        if (cmd.filter() != null) {
            Map<String, Object> normalized = SubscriptionFilter.normalize(cmd.filter());
            filterJson = SubscriptionFilter.toJson(normalized);
            filterHash = SubscriptionFilter.sha256Hex(filterJson);
            if (filterHash.equals(row.getFilterHash())) {
                filterJson = null;                        // 条件没变：不碰 filter 列（规范形照旧）
            } else {
                requireNoClash(row, filterHash);
            }
        }

        LambdaUpdateWrapper<WxSubscriptionEntity> wrapper = new LambdaUpdateWrapper<WxSubscriptionEntity>()
                .eq(WxSubscriptionEntity::getId, subscriptionId)
                .set(WxSubscriptionEntity::getUpdatedAt, OffsetDateTime.now());
        if (cmd.name() != null && !Objects.equals(name, row.getName())) {
            wrapper.set(WxSubscriptionEntity::getName, name);
        }
        if (mode != null && !deliveryMode.equals(row.getDeliveryMode())) {
            wrapper.set(WxSubscriptionEntity::getDeliveryMode, deliveryMode);
        }
        if (clearUrl) {
            if (row.getWebhookUrl() != null) {
                wrapper.set(WxSubscriptionEntity::getWebhookUrl, null);
            }
        } else if (givenUrl != null && !webhookUrl.equals(row.getWebhookUrl())) {
            wrapper.set(WxSubscriptionEntity::getWebhookUrl, webhookUrl);
        }
        if (filterJson != null) {
            // jsonb 列：wrapper 的 set 要自带 typeHandler（JsonbTypeHandler 口径，先例 WxTaskEntity.payload）
            wrapper.set(WxSubscriptionEntity::getFilter, filterJson,
                            "typeHandler=com.wechat.sync.server.common.JsonbTypeHandler")
                   .set(WxSubscriptionEntity::getFilterHash, filterHash);
        }
        if (cmd.enabled() != null) {
            if (cmd.enabled() != 0 && cmd.enabled() != 1) {
                throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, "enabled 只允许 0/1: " + cmd.enabled());
            }
            wrapper.set(WxSubscriptionEntity::getEnabled, cmd.enabled());
        }
        String orderMode = trimToNull(cmd.orderMode());      // 空白当作没给（NOT NULL 列不能被写成 null）
        if (orderMode != null) {
            wrapper.set(WxSubscriptionEntity::getOrderMode, normalizeMode(orderMode, ORDER_MODES, null, "order_mode"));
        }
        if (cmd.visibleSeconds() != null) {
            wrapper.set(WxSubscriptionEntity::getVisibleSeconds, requireRange(cmd.visibleSeconds(),
                    null, 1, VISIBLE_SECONDS_MAX, "visible_seconds"));
        }
        if (cmd.maxAttempts() != null) {
            wrapper.set(WxSubscriptionEntity::getMaxAttempts, requireRange(cmd.maxAttempts(),
                    null, 1, MAX_ATTEMPTS_MAX, "max_attempts"));
        }
        if (cmd.backoffBaseSeconds() != null) {
            wrapper.set(WxSubscriptionEntity::getBackoffBaseSeconds, requireRange(cmd.backoffBaseSeconds(),
                    null, 1, BACKOFF_BASE_MAX, "backoff_base_seconds"));
        }
        try {
            subscriptionMapper.update(null, wrapper);
        } catch (DuplicateKeyException e) {
            // 并发改成同一个条件：撞 uk(consumer_id, filter_hash)。没带 filter 却撞了只能是数据被别处改过，原样抛
            if (filterHash == null) {
                throw e;
            }
            requireNoClash(row, filterHash);
            throw e;
        }
        log.info("[Subscription] 更新订阅 id={} consumer={} name={} mode={} hash={} filter={}",
                subscriptionId, row.getConsumerId(), name, deliveryMode,
                filterHash != null ? filterHash : row.getFilterHash(),
                filterJson != null ? filterJson : row.getFilter());
        refreshSnapshot();
        return requireSubscription(subscriptionId);
    }

    /**
     * 软删（is_deleted=1 + enabled=0）。已删/不存在 → 10605。
     *
     * <p>投递行保留（账本只增不删，§2.3），但 v1.2.1 起<b>级联清队</b>：该订阅未投递的 PENDING 行
     * 整队置 SKIPPED、error 标 {@code subscription deleted}——认领查询全部排除已删订阅，这些行原本
     * 会永远停在 PENDING 成为假积压；置为已跳过既留了痕（记录页可见、可追溯），统计口径也干净
     * （积压只反映活订阅）。历史终态行（DELIVERED / SKIPPED / DEAD）不动。
     */
    @Transactional
    public void delete(long subscriptionId) {
        WxSubscriptionEntity row = requireSubscription(subscriptionId);
        subscriptionMapper.update(null, new LambdaUpdateWrapper<WxSubscriptionEntity>()
                .eq(WxSubscriptionEntity::getId, subscriptionId)
                .set(WxSubscriptionEntity::getIsDeleted, 1)
                .set(WxSubscriptionEntity::getEnabled, 0)
                .set(WxSubscriptionEntity::getUpdatedAt, OffsetDateTime.now()));
        int skipped = deliveryMapper.skipPendingOfDeletedSubscription(subscriptionId);
        log.info("[Subscription] 软删订阅 id={}（投递行保留，新触发自本时刻停止；未投递的 {} 行级联置为已跳过）",
                subscriptionId, skipped);
        if (row.getEnabled() != null && row.getEnabled() == 1) {
            refreshSnapshot();          // 只有原本启用的订阅在快照里；停用的本来就不在，不必刷
        }
    }

    /** 单查（未软删）；不存在/已删 → 10605。 */
    public WxSubscriptionEntity get(long subscriptionId) {
        return requireSubscription(subscriptionId);
    }

    /**
     * 分页列表（软删过滤；consumerId / enabled 可选过滤）。
     *
     * <p>{@code enabled} 是 {@code subscription.list} 契约里的可选过滤（§5.3 #34）。拆除旧接口时适配层读了它
     * 却没往下传，带上它等于没带——v1.2.0 补回，管理台订阅页的「启用 / 停用」筛选靠它。
     */
    public PageVO<WxSubscriptionEntity> list(Long consumerId, Integer enabled, long page, long pageSize) {
        return list(consumerId, enabled, null, page, pageSize);
    }

    /**
     * 分页列表加可选来源账号：返回「对该账号生效」的订阅——filter.accounts 缺失表示全局订阅，
     * 否则 JSON 数组须含该账号。账号只作参数绑定，不拼进 SQL；空白等同不过滤。
     */
    public PageVO<WxSubscriptionEntity> list(Long consumerId, Integer enabled, String account,
                                             long page, long pageSize) {
        String accountFilter = trimToNull(account);
        PageVO.PageParams pp = PageVO.clamp(page, pageSize);
        LambdaQueryWrapper<WxSubscriptionEntity> wrapper = new LambdaQueryWrapper<WxSubscriptionEntity>()
                .eq(WxSubscriptionEntity::getIsDeleted, 0)
                .eq(enabled != null, WxSubscriptionEntity::getEnabled, enabled)
                .and(accountFilter != null, w -> w.apply(
                        "filter->'accounts' IS NULL OR jsonb_exists(filter->'accounts', {0})", accountFilter))
                .orderByDesc(WxSubscriptionEntity::getId);
        if (consumerId != null) {
            wrapper.eq(WxSubscriptionEntity::getConsumerId, consumerId);
        }
        Page<WxSubscriptionEntity> result = subscriptionMapper.selectPage(new Page<>(pp.page(), pp.pageSize()), wrapper);
        return PageVO.of(result.getRecords(), result.getTotal(), pp.page(), pp.pageSize());
    }

    // ==================== 入参 record ====================

    /**
     * create 入参（处理器绑定 {@code subscription.create} 的 data 后构造；filter 为任意 JSON 对象，校验在
     * {@link SubscriptionFilter#normalize}）。deliveryMode 缺省 POLL、orderMode 缺省 PARALLEL。
     */
    public record CreateCommand(long consumerId, String name, Map<String, Object> filter,
                                String deliveryMode, String webhookUrl, String orderMode,
                                Integer visibleSeconds, Integer maxAttempts, Integer backoffBaseSeconds) {
    }

    /**
     * update 入参：null = 该字段不改（全部皆 null → 10101）。{@code name} 空串 = 清掉名称；{@code filter}
     * 是一份完整的条件（整体替换，不是与旧条件合并）。
     */
    public record UpdateCommand(String name, Map<String, Object> filter, String deliveryMode, Integer enabled,
                                String webhookUrl, String orderMode, Integer visibleSeconds, Integer maxAttempts,
                                Integer backoffBaseSeconds) {
    }

    /** create 产出：alreadyExists=true 时 subscription 为既有行（重复订阅幂等，不报错）。 */
    public record CreateResult(WxSubscriptionEntity subscription, boolean alreadyExists) {
    }

    // ==================== 内部 ====================

    /**
     * 录入时 SSRF 闸（§5.4「录入与派发前<b>双闸</b>」——派发前全量校验在 WebhookDispatcher，
     * 此处接线防配置进来就坏）：生效 URL = 订阅级 webhookUrl 覆写 consumer 级（§2.2），
     * 非空即 {@link WebhookUrlValidator#validate}（违规 10607）。resolution 不另行查消费者行
     * （订阅级为空且 mode=WEBHOOK 时才补查，POLL 订阅零额外开销）。
     */
    private void validateWebhookUrlForIngest(long consumerId, String deliveryMode, String webhookUrl) {
        String url = trimToNull(webhookUrl);
        if (url == null && MODE_WEBHOOK.equalsIgnoreCase(trimToNull(deliveryMode))) {
            url = consumerWebhookUrl(consumerId);
        }
        if (url != null) {
            WebhookUrlValidator.validate(url);
        }
    }

    /** 消费者级回调地址（可空：没启用 WEBHOOK 的消费者）。 */
    private String consumerWebhookUrl(long consumerId) {
        WxConsumerEntity consumer = consumerMapper.selectById(consumerId);
        return consumer == null ? null : trimToNull(consumer.getWebhookUrl());
    }

    /**
     * 改条件时的唯一性：新 hash 不能与本消费者另一棵未删订阅相同（uk(consumer_id, filter_hash) 在
     * UPDATE 上一样会撞，先查一次是为了给出说人话的 10401，而不是把约束名抛给调用方）。
     */
    private void requireNoClash(WxSubscriptionEntity row, String filterHash) {
        WxSubscriptionEntity clash = selectActive(row.getConsumerId(), filterHash);
        if (clash != null && !Objects.equals(clash.getId(), row.getId())) {
            throw new ApiException(ApiCode.UNIQUE_CONFLICT, "该消费者下已有相同条件的订阅（id="
                    + clash.getId() + (clash.getName() == null ? "" : "，" + clash.getName()) + "）");
        }
    }

    private void requireConsumer(long consumerId) {
        Long count = consumerMapper.selectCount(new LambdaQueryWrapper<WxConsumerEntity>()
                .eq(WxConsumerEntity::getId, consumerId)
                .eq(WxConsumerEntity::getIsDeleted, 0));
        if (count == null || count == 0) {
            throw WxErrorCode.subscriptionNotFound("消费者", consumerId);
        }
    }

    private WxSubscriptionEntity requireSubscription(long subscriptionId) {
        WxSubscriptionEntity row = subscriptionMapper.selectOne(
                new LambdaQueryWrapper<WxSubscriptionEntity>()
                        .eq(WxSubscriptionEntity::getId, subscriptionId)
                        .eq(WxSubscriptionEntity::getIsDeleted, 0)
                        .last("LIMIT 1"));
        if (row == null) {
            throw WxErrorCode.subscriptionNotFound("订阅", subscriptionId);
        }
        return row;
    }

    private WxSubscriptionEntity selectActive(long consumerId, String filterHash) {
        return subscriptionMapper.selectOne(new LambdaQueryWrapper<WxSubscriptionEntity>()
                .eq(WxSubscriptionEntity::getConsumerId, consumerId)
                .eq(WxSubscriptionEntity::getFilterHash, filterHash)
                .eq(WxSubscriptionEntity::getIsDeleted, 0)
                .last("LIMIT 1"));
    }

    /** 订阅有增删改：即时刷一次匹配器快照（没装配匹配器时什么都不做）。 */
    private void refreshSnapshot() {
        if (matcher != null) {
            matcher.refreshQuietly();
        }
    }

    /** 订阅名称：可空；给了就裁剪，空白视为没起名；超过列宽 10102。 */
    private String optionalName(String name) {
        String trimmed = trimToNull(name);
        if (trimmed != null && trimmed.length() > NAME_MAX) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, "name 超过最大 " + NAME_MAX + " 字符");
        }
        return trimmed;
    }

    /** 枚举归一：null/blank → 缺省（update 场景传 null 表示「已由调用方跳过」，不该走到这里）。 */
    private String normalizeMode(String value, Set<String> allowed, String fallback, String field) {
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            return fallback;
        }
        String upper = trimmed.toUpperCase(java.util.Locale.ROOT);
        if (!allowed.contains(upper)) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR,
                    field + " 只允许 " + String.join("/", allowed) + ": " + value);
        }
        return upper;
    }

    /** 数值界校验：null → 缺省（缺省也为 null 时表示调用方已跳过）；越界 10102。 */
    private Integer requireRange(Integer value, Integer fallback, int min, int max, String field) {
        if (value == null) {
            return fallback;
        }
        if (value < min || value > max) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR,
                    field + " 必须 " + min + ".." + max + ": " + value);
        }
        return value;
    }

    /** webhook_url 形式校验（http/https + ≤512；深度 SSRF 校验属 T10-5 派发前，此处不重复造）。 */
    private String requireWebhookUrl(String webhookUrl) {
        String trimmed = trimToNull(webhookUrl);
        if (trimmed == null) {
            return null;                             // 空 = 回落 consumer.webhook_url（§2.2）
        }
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, "webhook_url 必须以 http(s):// 开头");
        }
        if (trimmed.length() > WEBHOOK_URL_MAX) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR,
                    "webhook_url 超过最大 " + WEBHOOK_URL_MAX + " 字符");
        }
        return trimmed;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
