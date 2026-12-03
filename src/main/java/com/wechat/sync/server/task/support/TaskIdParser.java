package com.wechat.sync.server.task.support;

import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;

/**
 * 任务 id 统一解析：{@code task_id} / {@code task_schedule_id} 非数字 → 10102（PARAM_FORMAT_ERROR）
 * （TASK_DISPATCH §6 口径：10102 参数非法归业务信封）。消息化接口的任务处理器（msg.handler）用它
 * 解析 {@code data} 里落进来的 id：缺失 → 10101 由 {@code MessageData.requiredText} 先拦。
 */
public final class TaskIdParser {

    private TaskIdParser() {
    }

    /** 解析 id；负数不拦（selectById 未命中自然走 10400）。field 用于 10102 错误消息。 */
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
}
