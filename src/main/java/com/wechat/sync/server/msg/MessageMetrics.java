package com.wechat.sync.server.msg;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.HistogramSnapshot;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.IntSupplier;
import java.util.stream.Collectors;

/**
 * 消息化接口的运行指标（MESSAGE_API_DESIGN §7.6）：指标与日志都按 {@code type} / {@code stream} 打标签。
 *
 * <p>指标走 Micrometer（Spring Boot Actuator 的 {@code MeterRegistry}），在 {@code /actuator/metrics} 下读取：
 * <table>
 *   <tr><th>指标</th><th>类型</th><th>标签</th><th>含义</th></tr>
 *   <tr><td>{@value #PUSH}</td><td>Timer</td><td>{@code transport type code}</td>
 *       <td>条数 = COUNT，耗时 = 处理耗时，回执码分布 = {@code code}</td></tr>
 *   <tr><td>{@value #PULL}</td><td>Timer</td><td>{@code transport stream empty}</td>
 *       <td>耗时即挂起时长，{@code empty} 的占比即空返回率</td></tr>
 *   <tr><td>{@value #PUSH_BATCH_REJECTED}</td><td>Counter</td><td>{@code transport code}</td>
 *       <td>整批未处理的推送（批级校验 / 令牌无效 / 请求体不可读）</td></tr>
 *   <tr><td>{@value #EVENT}</td><td>Counter</td><td>{@code kind}</td>
 *       <td>单独计数的三类事件：{@value #EVENT_RATE_LIMITED} / {@value #EVENT_IDEMPOTENT_REPLAY} / {@value #EVENT_FORBIDDEN}</td></tr>
 *   <tr><td>{@value #WS_CONNECTIONS} / {@value #WS_SESSIONS}</td><td>Gauge</td><td>—</td>
 *       <td>当前 WebSocket 连接数 / 已认证会话数</td></tr>
 * </table>
 * 两个计时器带 P50 / P95 / P99（{@code <指标名>.percentile}，标签 {@code phi}）。
 *
 * <p>标签基数有界：{@code type} 只认类型总表里的名字（总表外的请求一律记作 {@code unknown}），
 * 调用方没法用任意字符串把指标撑爆。
 *
 * <p>日志：每个周期（缺省 5 分钟）出一行 INFO 摘要——各类消息的条数、失败数、P50 / P99，各条流的
 * 空返回率与耗时，三类事件的次数；该周期既没有流量也没有会话就不出。单条消息的访问日志在 DEBUG 级。
 *
 * <p>指标实现不在类路径上、或对象是手工构造的（单元测试）时用 {@link #NOOP}：所有方法都是空操作。
 */
@Slf4j
@Component
public class MessageMetrics {

    public static final String PUSH = "wxsync.msg.push";
    public static final String PUSH_BATCH_REJECTED = "wxsync.msg.push_batch_rejected";
    public static final String PULL = "wxsync.msg.pull";
    public static final String EVENT = "wxsync.msg.event";
    public static final String WS_CONNECTIONS = "wxsync.msg.ws.connections";
    public static final String WS_SESSIONS = "wxsync.msg.ws.sessions";

    /** 三类单独计数的事件（§7.6：「便于发现配置问题」）。 */
    public static final String EVENT_RATE_LIMITED = "rate_limited";
    public static final String EVENT_IDEMPOTENT_REPLAY = "idempotent_replay";
    public static final String EVENT_FORBIDDEN = "forbidden";

    /** 不在类型总表里的请求的 {@code type} 标签值。 */
    static final String UNKNOWN_TYPE = "unknown";
    private static final String METRIC_PREFIX = "wxsync.msg.";
    private static final Map<String, String> EVENT_NAMES = Map.of(
            EVENT_RATE_LIMITED, "限流", EVENT_IDEMPOTENT_REPLAY, "幂等回放", EVENT_FORBIDDEN, "权限拒绝");

    /** 空操作实例（手工构造对象的缺省值）。 */
    public static final MessageMetrics NOOP = new MessageMetrics((MeterRegistry) null);

    private final MeterRegistry registry;

    /** 上一次摘要日志时的读数（用来算「本周期」增量）。 */
    private Snapshot lastLogged = new Snapshot();

    @Autowired
    public MessageMetrics(ObjectProvider<MeterRegistry> registryProvider) {
        this(registryProvider.getIfAvailable());
    }

    MessageMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** 是否真的在记账（空操作实例为 false）。 */
    public boolean enabled() {
        return registry != null;
    }

    // ================================================================== 记账

    /**
     * 一条请求消息的回执落定。
     *
     * @param transport 传输通道
     * @param type      请求里的 {@code type}（总表外的值记作 {@code unknown}）
     * @param code      回执码
     * @param event     该条同时触发的事件（{@link #EVENT_RATE_LIMITED} / {@link #EVENT_IDEMPOTENT_REPLAY} /
     *                  {@link #EVENT_FORBIDDEN}），没有则为 null
     * @param nanos     处理耗时
     */
    public void push(MessageGateway.Transport transport, String type, Integer code, String event, long nanos) {
        if (registry == null) {
            return;
        }
        Timer.builder(PUSH)
                .tags("transport", tag(transport), "type", knownType(type), "code", String.valueOf(code))
                .publishPercentiles(0.5, 0.95, 0.99)
                .minimumExpectedValue(Duration.ofNanos(100_000))      // 100µs：亚毫秒的查询也有有意义的分位数
                .maximumExpectedValue(Duration.ofSeconds(30))
                .register(registry)
                .record(Math.max(0, nanos), TimeUnit.NANOSECONDS);
        if (event != null) {
            event(event);
        }
    }

    /** 整批推送未处理（批级校验 / 令牌无效 / 请求体不可读）。 */
    public void pushBatchRejected(MessageGateway.Transport transport, int code) {
        if (registry == null) {
            return;
        }
        Counter.builder(PUSH_BATCH_REJECTED)
                .tags("transport", tag(transport), "code", String.valueOf(code))
                .register(registry).increment();
    }

    /**
     * 一次拉取完成。
     *
     * @param empty 本批没有取到消息
     * @param nanos 从受理到返回的耗时（长轮询即挂起时长）
     */
    public void pull(MessageGateway.Transport transport, String stream, boolean empty, long nanos) {
        if (registry == null) {
            return;
        }
        Timer.builder(PULL)
                .tags("transport", tag(transport), "stream", String.valueOf(stream), "empty", String.valueOf(empty))
                .publishPercentiles(0.5, 0.95, 0.99)
                .minimumExpectedValue(Duration.ofNanos(100_000))
                .maximumExpectedValue(Duration.ofMinutes(10))
                .register(registry)
                .record(Math.max(0, nanos), TimeUnit.NANOSECONDS);
    }

    /** 三类事件之一（见类注释）。 */
    public void event(String kind) {
        if (registry == null) {
            return;
        }
        Counter.builder(EVENT).tags("kind", kind).register(registry).increment();
    }

    /** WebSocket 连接数 / 已认证会话数（量表；重复调用不会重复注册）。 */
    public void wsSessions(IntSupplier connections, IntSupplier sessions) {
        if (registry == null) {
            return;
        }
        Gauge.builder(WS_CONNECTIONS, connections, IntSupplier::getAsInt).register(registry);
        Gauge.builder(WS_SESSIONS, sessions, IntSupplier::getAsInt).register(registry);
    }

    private static String tag(MessageGateway.Transport transport) {
        return transport == null ? UNKNOWN_TYPE : transport.name().toLowerCase(Locale.ROOT);
    }

    private static String knownType(String type) {
        return type != null && MessageType.of(type).isPresent() ? type : UNKNOWN_TYPE;
    }

    // ================================================================== 摘要日志

    /**
     * 周期性摘要（周期 {@code wx-sync.msg.summary-interval-ms}）。只在该周期有流量 / 有事件 / 有会话时出一行，
     * 避免空闲时刷屏；关闭后台调度（{@code wx-sync.scheduling.enabled=false}）时不会运行。
     */
    @Scheduled(initialDelayString = "${wx-sync.msg.summary-interval-ms:300000}",
            fixedDelayString = "${wx-sync.msg.summary-interval-ms:300000}")
    public synchronized void logSummary() {
        if (registry == null) {
            return;
        }
        Snapshot now = snapshot();
        Delta delta = now.since(lastLogged);
        lastLogged = now;
        if (delta.idle() && now.wsSessions <= 0) {
            return;
        }
        log.info("[Msg] 运行摘要 {}；WebSocket 连接={} 会话={}", delta.render(), now.wsConnections, now.wsSessions);
    }

    /** 指标的当前读数（累计计数 + 各计时器的分位数窗口 + 量表）。 */
    Snapshot snapshot() {
        Snapshot out = new Snapshot();
        if (registry == null) {
            return out;
        }
        for (Meter meter : registry.getMeters()) {
            Meter.Id id = meter.getId();
            String name = id.getName();
            if (!name.startsWith(METRIC_PREFIX)) {
                continue;
            }
            if (meter instanceof Timer timer && (name.equals(PUSH) || name.equals(PULL))) {
                TimerReading reading = new TimerReading(id, timer.count(), timer.takeSnapshot());
                out.timers.put(reading.key(), reading);
            } else if (meter instanceof Counter counter && name.equals(EVENT)) {
                out.events.merge(id.getTag("kind"), (long) counter.count(), Long::sum);
            } else if (meter instanceof Counter counter && name.equals(PUSH_BATCH_REJECTED)) {
                out.batchRejected.merge(id.getTag("transport"), (long) counter.count(), Long::sum);
            } else if (meter instanceof Gauge gauge && name.equals(WS_CONNECTIONS)) {
                out.wsConnections = (int) gauge.value();
            } else if (meter instanceof Gauge gauge && name.equals(WS_SESSIONS)) {
                out.wsSessions = (int) gauge.value();
            }
        }
        return out;
    }

    /** 一个计时器的读数：累计条数 + 分位数窗口（{@code percentile(0.5)} 等取自这里，是计时器自己的滑动窗口）。 */
    record TimerReading(Meter.Id id, long count, HistogramSnapshot window) {
        String key() {
            return id.getName() + " " + id.getTags();
        }

        String tag(String name) {
            return id.getTag(name);
        }
    }

    /** 指标的一次读数：各计时器的累计条数与分位数窗口、事件 / 批级拒绝的累计次数、量表。 */
    static final class Snapshot {
        private final Map<String, TimerReading> timers = new TreeMap<>();
        private final Map<String, Long> events = new TreeMap<>();
        private final Map<String, Long> batchRejected = new TreeMap<>();
        private int wsConnections = -1;
        private int wsSessions = -1;

        /** 与上一次读数之差：本周期的增量（分位数窗口取这一次的）。 */
        Delta since(Snapshot before) {
            List<TimerReading> pushes = new ArrayList<>();
            List<TimerReading> pulls = new ArrayList<>();
            for (TimerReading t : timers.values()) {
                TimerReading prev = before.timers.get(t.key());
                long delta = t.count() - (prev == null ? 0 : prev.count());
                if (delta > 0) {
                    (t.id().getName().equals(PUSH) ? pushes : pulls)
                            .add(new TimerReading(t.id(), delta, t.window()));
                }
            }
            return new Delta(pushes, pulls, increased(events, before.events),
                    increased(batchRejected, before.batchRejected), wsConnections, wsSessions);
        }

        private static Map<String, Long> increased(Map<String, Long> now, Map<String, Long> before) {
            Map<String, Long> out = new TreeMap<>();
            now.forEach((key, count) -> {
                long delta = count - before.getOrDefault(key, 0L);
                if (delta > 0) {
                    out.put(key, delta);
                }
            });
            return out;
        }
    }

    /**
     * 一个周期的增量。
     *
     * @param pushes        推送：每个 (transport, type, code) 一项，{@code count} 是本周期条数
     * @param pulls         拉取：每个 (transport, stream, empty) 一项
     * @param events        kind → 次数
     * @param batchRejected transport → 整批未处理的次数
     */
    record Delta(List<TimerReading> pushes, List<TimerReading> pulls, Map<String, Long> events,
                 Map<String, Long> batchRejected, int wsConnections, int wsSessions) {

        boolean idle() {
            return pushes.isEmpty() && pulls.isEmpty() && events.isEmpty() && batchRejected.isEmpty();
        }

        /** 一行摘要，例如 {@code 推送 http：chat.list 120 次（失败 2，p50 1.8ms，p99 12.3ms）；…}。 */
        String render() {
            List<String> parts = new ArrayList<>();
            if (!pushes.isEmpty()) {
                parts.add("推送 " + renderTimers(pushes, "type", "code", "0", (fail, total) -> "失败 " + fail));
            }
            if (!pulls.isEmpty()) {
                parts.add("拉取 " + renderTimers(pulls, "stream", "empty", "false",
                        (empty, total) -> "空 " + (total == 0 ? 0 : Math.round(empty * 100.0 / total)) + "%"));
            }
            if (!events.isEmpty()) {
                parts.add("事件 " + events.entrySet().stream()
                        .map(e -> EVENT_NAMES.getOrDefault(e.getKey(), e.getKey()) + " " + e.getValue())
                        .collect(Collectors.joining("、")));
            }
            if (!batchRejected.isEmpty()) {
                parts.add("整批未处理 " + batchRejected.values().stream().mapToLong(Long::longValue).sum());
            }
            return String.join("；", parts);
        }

        /**
         * 按 transport → groupTag 汇总条数；分位数取 {@code splitTag == okValue} 的那个计时器
         * （推送取成功回执、拉取取取到消息的那一支），其余的合计数交给 {@code side} 渲染。
         */
        private static String renderTimers(List<TimerReading> readings, String groupTag, String splitTag,
                                           String okValue, BiFunction<Long, Long, String> side) {
            Map<String, Map<String, List<TimerReading>>> grouped = new TreeMap<>();
            for (TimerReading r : readings) {
                grouped.computeIfAbsent(r.tag("transport"), k -> new TreeMap<>())
                        .computeIfAbsent(r.tag(groupTag), k -> new ArrayList<>()).add(r);
            }
            List<String> transports = new ArrayList<>();
            for (Map.Entry<String, Map<String, List<TimerReading>>> byTransport : grouped.entrySet()) {
                List<String> groups = new ArrayList<>();
                for (Map.Entry<String, List<TimerReading>> group : byTransport.getValue().entrySet()) {
                    long total = 0;
                    long others = 0;
                    TimerReading ok = null;
                    for (TimerReading r : group.getValue()) {
                        total += r.count();
                        if (okValue.equals(r.tag(splitTag))) {
                            ok = r;
                        } else {
                            others += r.count();
                            if (ok == null) {
                                ok = r;               // 还没有更合适的一支：先拿它垫底
                            }
                        }
                    }
                    groups.add(group.getKey() + " " + total + " 次（" + side.apply(others, total)
                            + "，p50 " + millis(ok, 0.5) + "，p99 " + millis(ok, 0.99) + "）");
                }
                transports.add(byTransport.getKey() + "：" + String.join("；", groups));
            }
            return String.join("  ", transports);
        }

        private static String millis(TimerReading reading, double phi) {
            if (reading == null) {
                return "-";
            }
            for (ValueAtPercentile at : reading.window().percentileValues()) {
                if (Math.abs(at.percentile() - phi) < 1e-9) {
                    return String.format(Locale.ROOT, "%.1fms", at.value(TimeUnit.MILLISECONDS));
                }
            }
            return "-";
        }
    }
}
