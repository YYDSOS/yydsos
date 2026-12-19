package com.minimundo.next.core;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 主线程看门狗：分清"主线程被谁堵住"和"整个进程被系统冻住"。
 *
 * <p>真机现场里两种卡顿表现完全一样——界面不动、Choreographer 报 Skipped N
 * frames——但成因相反：前者要查我们的 hook 或目标自己的同步调用，后者是
 * 后台冻结/设备休眠，改代码没有意义。这里用两条时间线区分：</p>
 * <ul>
 *   <li>主线程心跳：主线程每 {@link #HEARTBEAT_MS} 自投递一次，记录时间戳；</li>
 *   <li>看门狗线程自己的循环间隔：如果它也一起停了同样久，说明整进程被冻。</li>
 * </ul>
 *
 * <p>判定为主线程阻塞时抓一次主线程栈（{@code Thread.getStackTrace} 快照），
 * 按栈签名去重后落盘——这是唯一能直接指出"卡在哪一行"的证据。</p>
 */
public final class MainThreadWatchdog {

    private static final String TAG = "MiniMundo";

    private static final int HEARTBEAT_MS = 50;

    /** 心跳迟到超过这个值就判定主线程阻塞。 */
    private static final long STALL_MS = 150;

    /** 阻塞栈最多落这么多条（去重前后都算）。 */
    private static final int MAX_DUMPS = 12;

    /** 去重签名表上限：长跑进程里阻塞点可能持续变化，不设上限就是内存泄漏。 */
    private static final int MAX_SIGNATURES = 64;

    /** 每条栈最多打这么多帧。 */
    private static final int FRAMES = 12;

    private static volatile boolean sStarted;
    private static volatile long sMainTick;
    private static volatile long sMainSeq;

    private static final Set<String> sSeenStacks = Collections.newSetFromMap(
            new ConcurrentHashMap<String, Boolean>());
    private static final AtomicInteger sDumps = new AtomicInteger();
    private static final AtomicInteger sRepeats = new AtomicInteger();
    private static final AtomicInteger sFrozen = new AtomicInteger();

    private MainThreadWatchdog() {
    }

    /** 只在克隆进程主线程调用一次；重复调用自我去重。 */
    public static void start() {
        if (sStarted) {
            return;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return;
        }
        sStarted = true;
        sMainTick = SystemClock.uptimeMillis();
        beat();
        Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "mm-watch");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private static void beat() {
        final Handler handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                sMainTick = SystemClock.uptimeMillis();
                sMainSeq++;
                handler.postDelayed(this, HEARTBEAT_MS);
            }
        }, HEARTBEAT_MS);
    }

    private static void loop() {
        while (true) {
            long before = SystemClock.uptimeMillis();
            try {
                Thread.sleep(HEARTBEAT_MS);
            } catch (InterruptedException e) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            long selfGap = now - before - HEARTBEAT_MS;
            long stall = now - sMainTick;
            if (stall < STALL_MS) {
                continue;
            }
            // 自己这条线程也停了 → 整进程被冻（后台冻结、设备休眠、cgroup
            // freezer），不是主线程被谁拖住。
            if (selfGap >= STALL_MS) {
                if (sFrozen.incrementAndGet() <= MAX_DUMPS) {
                    Log.w(TAG, "process frozen: ~" + Math.max(stall, selfGap)
                            + "ms (whole process stopped, not a main thread block)");
                }
                sMainTick = SystemClock.uptimeMillis();
                continue;
            }
            dump(stall);
            sMainTick = SystemClock.uptimeMillis();
        }
    }

    private static void dump(long stallMs) {
        StackTraceElement[] stack;
        long seq = sMainSeq;
        try {
            stack = Looper.getMainLooper().getThread().getStackTrace();
        } catch (Throwable t) {
            return;
        }
        if (stack == null || stack.length == 0) {
            return;
        }
        String signature = signature(stack);
        if (sDumps.get() >= MAX_DUMPS) {
            return;
        }
        if (sSeenStacks.size() >= MAX_SIGNATURES && !sSeenStacks.contains(signature)) {
            return;
        }
        if (!sSeenStacks.add(signature)) {
            int repeats = sRepeats.incrementAndGet();
            if (repeats % 20 == 0) {
                Log.w(TAG, "main thread stalled " + stallMs + "ms again on same stack ("
                        + repeats + " repeats)");
            }
            return;
        }
        if (sDumps.incrementAndGet() > MAX_DUMPS) {
            return;
        }
        Log.w(TAG, "main thread blocked " + stallMs + "ms at seq=" + seq + ", stack:");
        int frames = Math.min(stack.length, FRAMES);
        for (int i = 0; i < frames; i++) {
            Log.w(TAG, "    at " + stack[i]);
        }
    }

    /** 前 5 帧拼成签名：同一处阻塞重复发生时只记一次。 */
    private static String signature(StackTraceElement[] stack) {
        StringBuilder sb = new StringBuilder(stack.length * 24);
        int frames = Math.min(stack.length, 5);
        for (int i = 0; i < frames; i++) {
            sb.append(stack[i].getClassName()).append('.')
                    .append(stack[i].getMethodName()).append(':')
                    .append(stack[i].getLineNumber()).append(';');
        }
        return sb.toString();
    }
}
