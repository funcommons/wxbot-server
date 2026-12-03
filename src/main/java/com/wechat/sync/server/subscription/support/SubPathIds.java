package com.wechat.sync.server.subscription.support;

import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;

import java.util.Set;

/**
 * 订阅域 id 统一解析（TaskIdParser 同款口径）：非数字 → 10102；负数不拦（selectById 未命中自然走
 * 10605/10400）。消息化接口的订阅域处理器（msg.handler）与投递列表的状态过滤用它。
 */
public final class SubPathIds {

    private SubPathIds() {
    }

    /** 解析 id；field 用于 10102 错误消息。 */
    public static long parse(String raw, String field) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR, field + " 必须是数字: " + raw);
        }
    }

    /** 可选过滤值版：空/空白返回 null（不过滤），否则按 {@link #parse} 严格解析。 */
    public static Long parseOptional(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parse(raw, field);
    }

    /**
     * status 过滤值闭集校验：null/空白 = 不过滤、大小写不敏感；闭集外 → 10102。
     * 文案里的可取值清单按字典序列出——{@code Set.of} 的迭代序每次启动都可能不同，直接拼会让
     * 同一份代码在不同进程里回出不同的文案。
     */
    public static String requireStatus(String raw, Set<String> allowed) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String upper = raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (!allowed.contains(upper)) {
            throw new ApiException(ApiCode.PARAM_FORMAT_ERROR,
                    "status 只允许 " + String.join("/", new java.util.TreeSet<>(allowed)) + ": " + raw);
        }
        return upper;
    }
}
