package com.wechat.sync.server.subscription.mapper;

import lombok.Data;

/**
 * 补扫第二段的候选行（{@link WxSubscriptionDeliveryMapper#selectScopeBackstopCandidates}）：一颗带会话范围条件的
 * 订阅 × 一条窗口内的新消息。除会话范围以外的条件 SQL 已经判过；范围由服务层在内存里判
 * （{@code SubscriptionBackstopService}）。@Data 而非 record：MyBatis 自动映射走 setter，同
 * {@code WxMessageQueryMapper} 的行载体约定。
 */
@Data
public class ScopeBackstopRow {

    private long subscriptionId;

    private long consumerId;

    private long messageId;

    private int maxAttempts;

    /** 入队快照：可见性 / 在飞租约秒（订阅 visible_seconds） */
    private int leaseSeconds;

    private String chatUsername;

    /** 订阅的 filter（jsonb 转文本，解析在服务层） */
    private String filterJson;
}
