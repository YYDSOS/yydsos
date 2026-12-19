package com.minimundo.next.core;

import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 代理层耗时探针。
 *
 * <p>卡顿取证时分两层看：{@link MainThreadWatchdog} 回答"主线程卡了多久、卡在
 * 哪段栈"，这里回答"是不是我们的 binder 代理或文件 IO 代理把它拖住的"。</p>
 *
 * <p>快路径纪律：这两个方法每秒会被调用上千次（系统服务代理、libcore Os 代理），
 * 所以超时之前一次日志、一次字符串拼接都不能发生——标签只在真的超时时才拼。
 * 日志条数也封顶，避免探针自己变成卡顿源。</p>
 */
public final class Perf {

    private static final String TAG = "MiniMundo";

    /** 单次代理调用超过这个值才记一行。 */
    public static final long SLOW_HOOK_MS = 50;

    /** 每类探针最多记这么多行，超出后只在总结行里计数。 */
    private static final int MAX_LINES = 40;

    private static final AtomicInteger sHookLines = new AtomicInteger();
    private static final AtomicInteger sHookOverflow = new AtomicInteger();
    private static final AtomicInteger sIoLines = new AtomicInteger();

    private Perf() {
    }

    /** 计时起点；配合 {@link #slow(String, String, long)} 使用。 */
    public static long mark() {
        return SystemClock.elapsedRealtimeNanos();
    }

    /**
     * 记录一次系统服务代理调用耗时（只在超过 {@link #SLOW_HOOK_MS} 时落日志）。
     *
     * <p>服务名与方法名分开传：标签字符串只在真的超时时才拼。</p>
     */
    public static void slow(String service, String method, long startedNanos) {
        long ms = (SystemClock.elapsedRealtimeNanos() - startedNanos) / 1_000_000L;
        if (ms < SLOW_HOOK_MS) {
            return;
        }
        if (sHookLines.incrementAndGet() <= MAX_LINES) {
            Log.w(TAG, "slow hook: " + service + "." + method + " " + ms + "ms");
        } else if (sHookOverflow.incrementAndGet() == 1) {
            Log.w(TAG, "slow hook: log budget exhausted, further lines suppressed");
        }
    }

    /** 文件 IO 重定向代理的慢调用（阈值更高：IO 本身就可能慢）。 */
    public static void slowIo(String method, long startedNanos) {
        long ms = (SystemClock.elapsedRealtimeNanos() - startedNanos) / 1_000_000L;
        if (ms < 200) {
            return;
        }
        if (sIoLines.incrementAndGet() <= MAX_LINES) {
            Log.w(TAG, "slow io: " + method + " " + ms + "ms");
        }
    }
}
