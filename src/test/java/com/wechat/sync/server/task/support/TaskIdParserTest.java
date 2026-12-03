package com.wechat.sync.server.task.support;

import fun.commons.framework4j.web.ApiException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 任务域 id 解析口径（原 {@code TaskControllersTest} 的解析器段）：数字正常解析，其余 → 10102 且文案点名失败原因。 */
class TaskIdParserTest {

    @Test
    void parsesNumbersAndRejectsEverythingElseWith10102() {
        assertThat(TaskIdParser.parse("42", "task_id")).as("数字正常解析").isEqualTo(42L);
        assertThat(TaskIdParser.parse("-1", "task_id")).as("负数不拦（查不到自然走 10400）").isEqualTo(-1L);

        assertThatThrownBy(() -> TaskIdParser.parse("abc", "task_id"))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(10102);
                    assertThat(e.getMessage()).isEqualTo("task_id 必须是数字: abc");
                });
        assertThatThrownBy(() -> TaskIdParser.parse("1.5", "task_id"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
        assertThatThrownBy(() -> TaskIdParser.parse("", "task_id"))
                .as("空串由调用方的 requiredText 先拦成 10101；直接进来也是格式错而不是 NPE")
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
    }

    @Test
    void optionalVariantTreatsNullAndBlankAsNoFilter() {
        assertThat(TaskIdParser.parseOptional(null, "task_id")).as("null 透传不过滤").isNull();
        assertThat(TaskIdParser.parseOptional("  ", "task_id")).as("空白等价 null").isNull();
        assertThat(TaskIdParser.parseOptional("7", "task_id")).isEqualTo(7L);
        assertThatThrownBy(() -> TaskIdParser.parseOptional("x", "task_id"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
    }
}
