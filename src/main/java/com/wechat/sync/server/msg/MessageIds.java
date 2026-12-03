package com.wechat.sync.server.msg;

import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 服务端消息 ID：前缀 + ULID（Crockford Base32，26 字符）。
 *
 * <p>回执 / 下发 / 事件各自一个前缀（{@code s-} / {@code d-} / {@code e-}），日志里一眼可辨；
 * ULID 按时间有序且同毫秒内单调递增，满足信封对 {@code mid} 的约束
 * （8–64 字符、{@code [A-Za-z0-9_-]}，§4.1）。
 */
public final class MessageIds {

    private static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** 上一次发出的时间戳与 80 位随机位（高 40 / 低 40 位），同毫秒内对随机位加 1 保证单调。 */
    private static final AtomicLong LAST_TS = new AtomicLong(-1);
    private static final AtomicLong LAST_HI = new AtomicLong(0);
    private static final AtomicLong LAST_LO = new AtomicLong(0);
    private static final long HALF_MASK = (1L << 40) - 1;

    private MessageIds() {
    }

    /** 回执的 {@code mid}。 */
    public static String reply() {
        return "s-" + ulid();
    }

    /** 租约型下发的 {@code mid}。 */
    public static String dispatch() {
        return "d-" + ulid();
    }

    /** 事件流下发的 {@code mid}。 */
    public static String event() {
        return "e-" + ulid();
    }

    /** 单调 ULID：同一毫秒内递增随机位，随机位溢出则时间戳进 1 毫秒。 */
    public static synchronized String ulid() {
        long ts = System.currentTimeMillis();
        long last = LAST_TS.get();
        long hi;
        long lo;
        if (ts <= last) {
            ts = last;
            hi = LAST_HI.get();
            lo = LAST_LO.get() + 1;
            if (lo > HALF_MASK) {
                lo = 0;
                hi = hi + 1;
            }
            if (hi > HALF_MASK) {
                hi = 0;
                ts = last + 1;
            }
        } else {
            hi = RANDOM.nextLong() & HALF_MASK;
            lo = RANDOM.nextLong() & HALF_MASK;
        }
        LAST_TS.set(ts);
        LAST_HI.set(hi);
        LAST_LO.set(lo);

        char[] out = new char[26];
        for (int i = 9; i >= 0; i--) {
            out[i] = ALPHABET[(int) (ts & 31)];
            ts >>>= 5;
        }
        long value = (hi << 40) | lo;
        for (int i = 25; i >= 10; i--) {
            out[i] = ALPHABET[(int) (value & 31)];
            value >>>= 5;
        }
        return new String(out);
    }
}
