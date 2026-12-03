package com.wechat.sync.server.msg.pull;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 拉取的长轮询等待器（MESSAGE_API_DESIGN §9 实现要点 2）。
 *
 * <p>调用方先自己取一次；没取到再登记到一至多个「信号键」下挂起。唤醒有两种来源：
 * <ul>
 *   <li><b>按主体通知</b>：业务事务提交后 {@link #signal}（{@code afterCommit}，未提交的通知不会让等待者
 *       去认领一个还不可见的行）；</li>
 *   <li><b>兜底复核</b>：有等待者期间每 500 毫秒把全部等待者唤醒一遍——覆盖多实例部署下
 *       「别的实例提交、本实例收不到通知」的情形。</li>
 * </ul>
 * 唤醒后在 worker 线程上重新取件；取到即完成，没取到继续等，到 {@code wait_ms} 返回空结果。
 *
 * <p>「认领发生在返回那一刻」：挂起期间不占任何租约，连接中断只是取消等待、不留已认领未送达的行。
 */
@Slf4j
@Component
public class PullWaiter {

    /** 兜底复核节拍。 */
    static final long FALLBACK_INTERVAL_MS = 500L;

    /** 事件流的全局信号键。 */
    public static final String EVENT_KEY = "event";

    private static final String POOL = "msg-pull";

    private final Map<String, Set<Waiter<?>>> waiters = new ConcurrentHashMap<>();

    private final Object tickerLock = new Object();
    private ScheduledFuture<?> ticker;

    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(named("msg-pull-timer"));
    private final ExecutorService worker = new java.util.concurrent.ThreadPoolExecutor(
            2, 32, 60L, TimeUnit.SECONDS, new java.util.concurrent.SynchronousQueue<>(), named(POOL),
            new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());

    /** 任务流信号键：某账号有可认领任务。 */
    public static String taskKey(String account) {
        return "task:" + account;
    }

    /** 投递流信号键：某消费者有可认领投递。 */
    public static String deliveryKey(long consumerId) {
        return "delivery:" + consumerId;
    }

    // ------------------------------------------------------------------ 等待

    /**
     * 挂起等待。
     *
     * @param refetch 醒来后的取件动作（在 worker 线程上执行）；返回空表示仍无货
     * @param keys    监听的信号键
     * @param waitMs  最长等待毫秒数（&gt; 0）
     * @param empty   超时时的返回值
     */
    public <T> CompletableFuture<T> await(Callable<Optional<T>> refetch, Collection<String> keys, long waitMs, T empty) {
        Waiter<T> waiter = new Waiter<>(refetch, keys, waitMs, empty);
        // 登记与排定时器在同一把锁内：unregister 也持这把锁，避免「已完成的等待者被漏在表里」
        synchronized (waiter) {
            for (String key : keys) {
                waiters.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet()).add(waiter);
            }
            startTicker();
            waiter.timeoutHandle = timer.schedule(waiter::timeout, waitMs, TimeUnit.MILLISECONDS);
        }
        return waiter.future;
    }

    /** 当前挂起的等待者数量（观测 / 测试用）。 */
    public int waiting() {
        int n = 0;
        for (Set<Waiter<?>> set : waiters.values()) {
            n += set.size();
        }
        return n;
    }

    /** 是否有等待者挂在某个键上（测试 / 观测用）。 */
    public boolean hasWaiters(String key) {
        Set<Waiter<?>> set = waiters.get(key);
        return set != null && !set.isEmpty();
    }

    // ------------------------------------------------------------------ 唤醒

    /**
     * 通知某键下的等待者。有事务时登记为提交后执行——认领查询看不到未提交的行，
     * 提交前唤醒只会得到一次空取件。
     */
    public void signal(String key) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    fire(key);
                }
            });
        } else {
            fire(key);
        }
    }

    /** 立即唤醒某键下的全部等待者（不走事务同步）。 */
    public void fire(String key) {
        Set<Waiter<?>> set = waiters.get(key);
        if (set == null || set.isEmpty()) {
            return;
        }
        for (Waiter<?> waiter : new ArrayList<>(set)) {
            waiter.wake();
        }
    }

    private void startTicker() {
        synchronized (tickerLock) {
            if (ticker == null) {
                ticker = timer.scheduleAtFixedRate(this::sweep, FALLBACK_INTERVAL_MS, FALLBACK_INTERVAL_MS,
                        TimeUnit.MILLISECONDS);
            }
        }
    }

    /** 兜底复核：把全部等待者唤醒一遍（各自重新取件）。没有等待者时停掉定时器。 */
    private void sweep() {
        List<Waiter<?>> all = new ArrayList<>();
        for (Set<Waiter<?>> set : waiters.values()) {
            all.addAll(set);
        }
        if (all.isEmpty()) {
            synchronized (tickerLock) {
                if (ticker != null && waiters.isEmpty()) {
                    ticker.cancel(false);
                    ticker = null;
                }
            }
            return;
        }
        for (Waiter<?> waiter : all) {
            waiter.wake();
        }
    }

    // ------------------------------------------------------------------ 停机

    /** 停机：唤醒全部等待者（各自完成），关闭线程池。 */
    @PreDestroy
    public void shutdown() {
        List<Waiter<?>> all = new ArrayList<>();
        for (Set<Waiter<?>> set : waiters.values()) {
            all.addAll(set);
        }
        for (Waiter<?> waiter : all) {
            waiter.abort();
        }
        timer.shutdownNow();
        worker.shutdown();
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------ 内部

    private final class Waiter<T> implements Runnable {

        private final Callable<Optional<T>> refetch;
        private final List<String> keys;
        private final long deadline;
        private final T empty;
        private final CompletableFuture<T> future = new CompletableFuture<>();

        private boolean fetching;
        private boolean timedOut;
        private boolean done;
        private volatile ScheduledFuture<?> timeoutHandle;

        Waiter(Callable<Optional<T>> refetch, Collection<String> keys, long waitMs, T empty) {
            this.refetch = refetch;
            this.keys = List.copyOf(keys);
            this.deadline = System.currentTimeMillis() + waitMs;
            this.empty = empty;
        }

        /** 唤醒：已在取件中则忽略（取完会重新登记）。 */
        void wake() {
            synchronized (this) {
                if (done || fetching) {
                    return;
                }
                fetching = true;
            }
            try {
                worker.execute(this);
            } catch (java.util.concurrent.RejectedExecutionException e) {
                synchronized (this) {
                    fetching = false;
                }
            }
        }

        /** 停机 / 取消：不再取件，以空结果结束。 */
        void abort() {
            synchronized (this) {
                if (done) {
                    return;
                }
                done = true;
                unregister();
            }
            future.complete(empty);
        }

        /** 超时：空闲则立即结束；正在取件则由取件线程收尾（取到了就交付）。 */
        void timeout() {
            boolean finish;
            synchronized (this) {
                if (done) {
                    return;
                }
                timedOut = true;
                finish = !fetching;
                if (finish) {
                    done = true;
                    unregister();
                }
            }
            if (finish) {
                future.complete(empty);
            }
        }

        @Override
        public void run() {
            Optional<T> result;
            try {
                if (future.isCancelled()) {
                    result = Optional.empty();      // 调用方已离开：不再认领
                } else {
                    result = refetch.call();
                }
            } catch (Throwable e) {
                synchronized (this) {
                    done = true;
                    unregister();
                }
                future.completeExceptionally(e);
                return;
            }
            boolean deliver;
            boolean finish;
            synchronized (this) {
                fetching = false;
                deliver = result.isPresent();
                finish = deliver || timedOut || future.isCancelled();
                if (finish) {
                    done = true;
                    unregister();
                }
            }
            if (finish) {
                future.complete(deliver ? result.get() : empty);
            }
        }

        void unregister() {
            ScheduledFuture<?> handle = timeoutHandle;
            if (handle != null) {
                handle.cancel(false);
            }
            for (String key : keys) {
                waiters.computeIfPresent(key, (k, set) -> {
                    set.remove(this);
                    return set.isEmpty() ? null : set;
                });
            }
        }
    }

    private static ThreadFactory named(String prefix) {
        AtomicInteger seq = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, prefix + "-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }
}
