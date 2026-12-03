package com.wechat.sync.server.msg;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 运行指标（MESSAGE_API_DESIGN §7.6）：按 type / stream 打标签的计时器与计数器、有界的标签基数、
 * 摘要日志用的周期增量；以及没有指标实现时的空操作。
 */
class MessageMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MessageMetrics metrics = new MessageMetrics(registry);

    @AfterEach
    void close() {
        registry.close();
    }

    @Test
    void noopInstanceIgnoresEveryCall() {
        assertThat(MessageMetrics.NOOP.enabled()).isFalse();
        assertThatCode(() -> {
            MessageMetrics.NOOP.push(MessageGateway.Transport.HTTP, "task.create", 0, MessageMetrics.EVENT_FORBIDDEN, 1);
            MessageMetrics.NOOP.pushBatchRejected(MessageGateway.Transport.HTTP, 10200);
            MessageMetrics.NOOP.pull(MessageGateway.Transport.WEBSOCKET, "task", true, 1);
            MessageMetrics.NOOP.event(MessageMetrics.EVENT_RATE_LIMITED);
            MessageMetrics.NOOP.wsSessions(() -> 1, () -> 1);
            MessageMetrics.NOOP.logSummary();
        }).doesNotThrowAnyException();
        assertThat(MessageMetrics.NOOP.snapshot().since(new MessageMetrics.Snapshot()).idle()).isTrue();
    }

    @Test
    void pushIsTimedByTransportTypeAndReplyCode() {
        metrics.push(MessageGateway.Transport.HTTP, "task.create", 0, null, TimeUnit.MILLISECONDS.toNanos(3));
        metrics.push(MessageGateway.Transport.HTTP, "task.create", 0, null, TimeUnit.MILLISECONDS.toNanos(1));
        metrics.push(MessageGateway.Transport.HTTP, "task.create", 10400, null, TimeUnit.MILLISECONDS.toNanos(1));
        metrics.push(MessageGateway.Transport.WEBSOCKET, "task.create", 0, null, TimeUnit.MILLISECONDS.toNanos(20));

        Timer ok = registry.get(MessageMetrics.PUSH)
                .tags("transport", "http", "type", "task.create", "code", "0").timer();
        assertThat(ok.count()).isEqualTo(2);
        assertThat(ok.totalTime(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(3);
        assertThat(registry.get(MessageMetrics.PUSH)
                .tags("transport", "http", "type", "task.create", "code", "10400").timer().count()).isEqualTo(1);
        assertThat(registry.get(MessageMetrics.PUSH)
                .tags("transport", "websocket", "type", "task.create", "code", "0").timer().count()).isEqualTo(1);

        // P50 / P95 / P99：作为同名 .percentile 指标、以 phi 为标签发布（/actuator/metrics 下可按标签取）
        for (String phi : new String[]{"0.5", "0.95", "0.99"}) {
            assertThat(registry.get(MessageMetrics.PUSH + ".percentile")
                    .tags("transport", "http", "type", "task.create", "code", "0", "phi", phi).gauge().value())
                    .as("phi=%s（秒）", phi).isGreaterThan(0.0).isLessThanOrEqualTo(0.05);
        }
    }

    @Test
    void typesOutsideTheCatalogCollapseIntoOneTagValue() {
        metrics.push(MessageGateway.Transport.HTTP, "no_such.type", 10102, null, 1);
        metrics.push(MessageGateway.Transport.HTTP, "made.up.by.caller", 10102, null, 1);
        metrics.push(MessageGateway.Transport.HTTP, null, 10102, null, 1);

        assertThat(registry.find(MessageMetrics.PUSH).meters()).as("计时器本体：三个请求合成一个标签值").hasSize(1);
        assertThat(registry.find(MessageMetrics.PUSH).tag("type", "unknown").timer().count()).isEqualTo(3);
    }

    @Test
    void theThreeEventKindsAreCountedSeparately() {
        metrics.push(MessageGateway.Transport.HTTP, "task.list", 10300, MessageMetrics.EVENT_FORBIDDEN, 1);
        metrics.push(MessageGateway.Transport.HTTP, "message.report", 10500, MessageMetrics.EVENT_RATE_LIMITED, 1);
        metrics.push(MessageGateway.Transport.HTTP, "reg_code.issue", 0, MessageMetrics.EVENT_IDEMPOTENT_REPLAY, 1);
        metrics.event(MessageMetrics.EVENT_RATE_LIMITED);

        assertThat(registry.get(MessageMetrics.EVENT).tag("kind", "forbidden").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(MessageMetrics.EVENT).tag("kind", "rate_limited").counter().count()).isEqualTo(2.0);
        assertThat(registry.get(MessageMetrics.EVENT).tag("kind", "idempotent_replay").counter().count()).isEqualTo(1.0);
    }

    @Test
    void pullIsTimedByStreamWithAnEmptyFlagAndRejectionsByCode() {
        metrics.pull(MessageGateway.Transport.HTTP, "task", true, TimeUnit.MILLISECONDS.toNanos(2000));
        metrics.pull(MessageGateway.Transport.HTTP, "task", false, TimeUnit.MILLISECONDS.toNanos(5));
        metrics.pull(MessageGateway.Transport.WEBSOCKET, "event", false, TimeUnit.MILLISECONDS.toNanos(500));
        metrics.pushBatchRejected(MessageGateway.Transport.HTTP, 10200);
        metrics.pushBatchRejected(MessageGateway.Transport.HTTP, 10200);
        metrics.pushBatchRejected(MessageGateway.Transport.WEBSOCKET, 10101);

        // 空返回率 = empty=true 的条数 / 总条数，挂起时长就是计时器的耗时
        assertThat(registry.get(MessageMetrics.PULL)
                .tags("transport", "http", "stream", "task", "empty", "true").timer().totalTime(TimeUnit.MILLISECONDS))
                .isGreaterThanOrEqualTo(2000);
        assertThat(registry.get(MessageMetrics.PULL)
                .tags("transport", "http", "stream", "task", "empty", "false").timer().count()).isEqualTo(1);
        assertThat(registry.get(MessageMetrics.PULL)
                .tags("transport", "websocket", "stream", "event", "empty", "false").timer().count()).isEqualTo(1);
        assertThat(registry.get(MessageMetrics.PUSH_BATCH_REJECTED)
                .tags("transport", "http", "code", "10200").counter().count()).isEqualTo(2.0);
        assertThat(registry.get(MessageMetrics.PUSH_BATCH_REJECTED)
                .tags("transport", "websocket", "code", "10101").counter().count()).isEqualTo(1.0);
    }

    @Test
    void websocketGaugesFollowTheirSuppliers() {
        AtomicInteger connections = new AtomicInteger(3);
        AtomicInteger sessions = new AtomicInteger(2);
        metrics.wsSessions(connections::get, sessions::get);
        metrics.wsSessions(connections::get, sessions::get);     // 重复绑定不重复注册

        assertThat(registry.get(MessageMetrics.WS_CONNECTIONS).gauge().value()).isEqualTo(3.0);
        assertThat(registry.get(MessageMetrics.WS_SESSIONS).gauge().value()).isEqualTo(2.0);
        connections.set(5);
        sessions.set(4);
        assertThat(registry.get(MessageMetrics.WS_CONNECTIONS).gauge().value()).isEqualTo(5.0);
        assertThat(registry.get(MessageMetrics.WS_SESSIONS).gauge().value()).isEqualTo(4.0);
    }

    @Test
    void summaryDescribesOnlyWhatHappenedSinceThePreviousReading() {
        MessageMetrics.Snapshot before = metrics.snapshot();
        metrics.push(MessageGateway.Transport.HTTP, "chat.list", 0, null, TimeUnit.MILLISECONDS.toNanos(3));
        metrics.push(MessageGateway.Transport.HTTP, "chat.list", 0, null, TimeUnit.MILLISECONDS.toNanos(1));
        metrics.push(MessageGateway.Transport.HTTP, "chat.list", 10400, null, TimeUnit.MILLISECONDS.toNanos(1));
        metrics.pull(MessageGateway.Transport.HTTP, "task", true, TimeUnit.MILLISECONDS.toNanos(5));
        metrics.pull(MessageGateway.Transport.HTTP, "task", true, TimeUnit.MILLISECONDS.toNanos(5));
        metrics.pull(MessageGateway.Transport.HTTP, "task", false, TimeUnit.MILLISECONDS.toNanos(50));
        metrics.event(MessageMetrics.EVENT_RATE_LIMITED);
        metrics.pushBatchRejected(MessageGateway.Transport.HTTP, 10200);
        metrics.pushBatchRejected(MessageGateway.Transport.HTTP, 10102);
        MessageMetrics.Snapshot after = metrics.snapshot();

        MessageMetrics.Delta delta = after.since(before);

        assertThat(delta.pushes()).hasSize(2);
        assertThat(delta.pushes()).filteredOn(r -> "0".equals(r.tag("code"))).singleElement()
                .satisfies(r -> assertThat(r.count()).isEqualTo(2));
        assertThat(delta.pulls()).hasSize(2);
        assertThat(delta.events()).containsExactlyEntriesOf(Map.of("rate_limited", 1L));
        assertThat(delta.batchRejected()).containsExactlyEntriesOf(Map.of("http", 2L));
        String summary = delta.render();
        assertThat(summary)
                .contains("推送 http：chat.list 3 次（失败 1，p50 ")
                .contains("拉取 http：task 3 次（空 67%，p50 ")
                .contains("事件 限流 1")
                .contains("整批未处理 2");
        assertThat(summary).as("分位数来自计时器自身的窗口，按毫秒给出").containsPattern("p99 [0-9]+\\.[0-9]ms");

        // 两次读数之间没有新流量：增量为空（摘要日志因此不出）
        assertThat(metrics.snapshot().since(after).idle()).isTrue();
        assertThat(metrics.snapshot().since(after).render()).isEmpty();
    }

    @Test
    void logSummaryEmitsNothingWhenIdleAndDoesNotFail() {
        metrics.logSummary();                                   // 没有任何流量
        metrics.push(MessageGateway.Transport.HTTP, "status.get", 0, null, 1);
        metrics.logSummary();                                   // 上一行之后有 1 条
        assertThat(registry.get(MessageMetrics.PUSH).tags("transport", "http", "type", "status.get", "code", "0")
                .timer().count()).isEqualTo(1);
    }
}
