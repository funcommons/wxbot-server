package com.wechat.sync.server.msg.pull;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 长轮询等待器：信号唤醒、超时返回空、兜底复核、事务提交后才唤醒、取消后不再取件。
 */
class PullWaiterTest {

    private final PullWaiter waiter = new PullWaiter();

    @AfterEach
    void tearDown() {
        waiter.shutdown();
    }

    /** 轮询等待（上限 3 秒）：等待器在别的线程上取件。 */
    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3_000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).as("条件应在 3 秒内成立").isTrue();
    }

    @Test
    void refetchThatFindsSomethingCompletesTheFuture() throws Exception {
        CompletableFuture<String> future = waiter.await(() -> Optional.of("delivered"), List.of("task:a"),
                5_000, "EMPTY");

        assertThat(future.get(2, TimeUnit.SECONDS)).isEqualTo("delivered");
        assertThat(waiter.waiting()).isZero();
    }

    @Test
    void signalWakesTheWaiterAndDeliversOnceDataIsThere() throws Exception {
        AtomicInteger fetches = new AtomicInteger();
        CompletableFuture<String> future = waiter.await(() -> fetches.getAndIncrement() == 0
                ? Optional.empty() : Optional.of("task-1"), List.of(PullWaiter.taskKey("wxid_a")), 5_000, "EMPTY");

        waiter.fire("task:wxid_a");                 // 提前的一次空唤醒：取不到，继续等
        await(() -> fetches.get() >= 1);
        assertThat(future).as("空唤醒后仍在等待").isNotDone();
        assertThat(waiter.hasWaiters("task:wxid_a")).isTrue();

        waiter.signal("task:wxid_a");               // 没有事务：立即唤醒

        assertThat(future.get(3, TimeUnit.SECONDS)).isEqualTo("task-1");
        assertThat(fetches.get()).isGreaterThanOrEqualTo(2);
        assertThat(waiter.hasWaiters("task:wxid_a")).isFalse();
    }

    @Test
    void timeoutReturnsTheEmptyResultWithoutClaimingAgain() throws Exception {
        AtomicInteger fetches = new AtomicInteger();
        long started = System.currentTimeMillis();
        CompletableFuture<String> future = waiter.await(() -> {
            fetches.incrementAndGet();
            return Optional.empty();
        }, List.of("delivery:9"), 300, "EMPTY");

        assertThat(future.get(3, TimeUnit.SECONDS)).isEqualTo("EMPTY");
        assertThat(System.currentTimeMillis() - started).as("大约等到 wait_ms 才返回").isGreaterThanOrEqualTo(250L);
        assertThat(waiter.waiting()).isZero();
    }

    @Test
    void fallbackSweepRechecksWithoutAnySignal() throws Exception {
        long after = System.currentTimeMillis() + 250;      // 兜底节拍 500ms：等它在无人通知的情况下自己醒
        CompletableFuture<String> future = waiter.await(() -> Optional.ofNullable(
                System.currentTimeMillis() >= after ? "late" : null), List.of(PullWaiter.EVENT_KEY),
                5_000, "EMPTY");

        assertThat(future.get(4, TimeUnit.SECONDS)).as("多实例部署下别的实例提交也要能醒").isEqualTo("late");
    }

    @Test
    void signalInsideATransactionFiresOnlyAfterCommit() throws Exception {
        AtomicBoolean ready = new AtomicBoolean(false);
        AtomicInteger fetches = new AtomicInteger();
        CompletableFuture<String> future = waiter.await(() -> {
            fetches.incrementAndGet();
            return ready.get() ? Optional.of("event") : Optional.empty();
        }, List.of(PullWaiter.EVENT_KEY), 5_000, "EMPTY");

        TransactionSynchronizationManager.initSynchronization();
        try {
            ready.set(true);
            waiter.signal(PullWaiter.EVENT_KEY);            // 事务内：只登记，不唤醒
            assertThat(TransactionSynchronizationManager.getSynchronizations()).hasSize(1);
            Thread.sleep(100);
            assertThat(fetches.get()).as("提交前不应取件（认领查询看不到未提交的行）").isZero();

            TransactionSynchronizationUtils.triggerAfterCommit();
            assertThat(future.get(3, TimeUnit.SECONDS)).isEqualTo("event");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void signalOnAnUnrelatedKeyDoesNotWake() throws Exception {
        AtomicInteger fetches = new AtomicInteger();
        CompletableFuture<String> future = waiter.await(() -> {
            fetches.incrementAndGet();
            return Optional.empty();
        }, List.of(PullWaiter.taskKey("wxid_a")), 5_000, "EMPTY");

        waiter.fire("task:wxid_other");
        waiter.fire("delivery:1");
        Thread.sleep(150);

        assertThat(fetches.get()).as("别的账号 / 别的消费者的信号不惊动本等待者").isZero();
        assertThat(future).isNotDone();
        future.cancel(true);
    }

    @Test
    void cancelledFutureNeverRefetches() throws Exception {
        AtomicInteger fetches = new AtomicInteger();
        CompletableFuture<String> future = waiter.await(() -> {
            fetches.incrementAndGet();
            return Optional.of("claimed");
        }, List.of("task:wxid_a"), 5_000, "EMPTY");

        future.cancel(true);                       // 客户端已离开
        waiter.fire("task:wxid_a");
        Thread.sleep(150);

        assertThat(fetches.get()).as("取消后不再认领（不留已认领未送达的行）").isZero();
        assertThat(waiter.waiting()).isZero();
    }

    @Test
    void refetchFailureSurfacesOnTheFuture() {
        CompletableFuture<String> future = waiter.await(() -> {
            throw new IllegalStateException("db down");
        }, List.of("task:wxid_a"), 5_000, "EMPTY");
        waiter.fire("task:wxid_a");

        assertThat(future).isCompletedExceptionally();
    }

    @Test
    void shutdownCompletesPendingWaitersWithEmpty() throws Exception {
        CompletableFuture<String> future = waiter.await(() -> Optional.empty(), List.of("task:wxid_a"),
                30_000, "EMPTY");

        waiter.shutdown();

        assertThat(future.get(2, TimeUnit.SECONDS)).isEqualTo("EMPTY");
        assertThat(waiter.waiting()).isZero();
    }
}
