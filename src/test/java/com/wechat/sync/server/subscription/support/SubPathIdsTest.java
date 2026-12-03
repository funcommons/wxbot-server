package com.wechat.sync.server.subscription.support;

import fun.commons.framework4j.web.ApiException;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 订阅域 id / 状态过滤的解析口径（原 {@code SubscriptionControllersTest} 的入口拦截段）：非数字 → 10102；
 * status 闭集大小写不敏感、空 = 不过滤；闭集外的文案把可取值按<b>字典序</b>列全——{@code Set.of} 的迭代序
 * 每次启动都可能不同，直接拼会让同一份代码在不同进程里回出不同的文案（同码不同文案会让客户端的对账 /
 * 日志聚合对不上）。
 */
class SubPathIdsTest {

    @Test
    void parsesNumbersAndRejectsEverythingElseWith10102() {
        assertThat(SubPathIds.parse("42", "subscription_id")).isEqualTo(42L);
        assertThatThrownBy(() -> SubPathIds.parse("abc", "subscription_id"))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(10102);
                    assertThat(e.getMessage()).isEqualTo("subscription_id 必须是数字: abc");
                });
        assertThat(SubPathIds.parseOptional(null, "consumer_id")).isNull();
        assertThat(SubPathIds.parseOptional(" ", "consumer_id")).isNull();
        assertThat(SubPathIds.parseOptional("7", "consumer_id")).isEqualTo(7L);
        assertThatThrownBy(() -> SubPathIds.parseOptional("x", "consumer_id"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));
    }

    @Test
    void statusFilterIsCaseInsensitiveAndBlankMeansNoFilter() {
        Set<String> allowed = Set.of("PENDING", "DISPATCHED", "DELIVERED", "DEAD");

        assertThat(SubPathIds.requireStatus(null, allowed)).isNull();
        assertThat(SubPathIds.requireStatus("   ", allowed)).isNull();
        assertThat(SubPathIds.requireStatus(" dead ", allowed)).as("归一成大写").isEqualTo("DEAD");
        assertThat(SubPathIds.requireStatus("Pending", allowed)).isEqualTo("PENDING");
    }

    @Test
    void unknownStatusListsTheAllowedValuesInDictionaryOrder() {
        Set<String> allowed = Set.of("PENDING", "DISPATCHED", "DELIVERED", "DEAD");

        assertThatThrownBy(() -> SubPathIds.requireStatus("WHAT", allowed))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(10102);
                    assertThat(e.getMessage())
                            .as("可取值按字典序，与 Set 的迭代序无关")
                            .isEqualTo("status 只允许 DEAD/DELIVERED/DISPATCHED/PENDING: WHAT");
                });

        // 无论 Set 怎么迭代，文案只有一种
        for (int i = 0; i < 20; i++) {
            Set<String> reshuffled = Set.of("DEAD", "PENDING", "DELIVERED", "DISPATCHED");
            String message = assertRejected(reshuffled);
            assertThat(message).isEqualTo("status 只允许 DEAD/DELIVERED/DISPATCHED/PENDING: nope");
        }
    }

    private static String assertRejected(Set<String> allowed) {
        try {
            SubPathIds.requireStatus("nope", allowed);
            throw new AssertionError("应当抛 10102");
        } catch (ApiException e) {
            return e.getMessage();
        }
    }
}
