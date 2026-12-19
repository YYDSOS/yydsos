package com.minimundo.next.core;

import android.content.Context;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;

/** 引擎门面：每个进程在 provider 安装期完成 hook 安装。 */
public final class Engine {

    private static final String TAG = "MiniMundo";

    private static final AtomicBoolean sHooked = new AtomicBoolean(false);
    private static volatile Context sAppContext;

    private Engine() {
    }

    public static Context context() {
        return sAppContext;
    }

    public static void attach(Context base) {
        if (sAppContext == null && base != null) {
            sAppContext = base.getApplicationContext() != null
                    ? base.getApplicationContext() : base;
        }
        if (sAppContext != null) {
            com.minimundo.next.clone.CloneConfig.load(sAppContext);
        }
    }

    public static void selfBootstrap() {
        if (!com.minimundo.next.clone.TargetProcess.isTarget()) {
            Log.i(TAG, "bootstrap skipped: host process ("
                    + com.minimundo.next.clone.TargetProcess.detail() + ")");
            return;
        }
        Context ctx = sAppContext;
        if (ctx == null) {
            // attach 之前被调用（provider 早于 Application 的时序变体）时
            // 不能占用安装标记，否则 context 就绪后再也不会安装 hook。
            Log.e(TAG, "bootstrap skipped: no context yet");
            return;
        }
        if (!sHooked.compareAndSet(false, true)) {
            return;
        }
        // 崩溃拦截最先装：后面每个 hook 都可能把目标引到未预期路径上，
        // 先有兜底才能拿到现场而不是"进程没了、日志停在半句"。
        // 取证（写文件 + 事件）无条件执行；"崩溃兜底"开关只控制 handle 里
        // 是否吞掉后台非致命异常，关闭时异常一律交回原 handler（系统默认）。
        install("CrashGuard", new Runnable() {
            @Override
            public void run() {
                CrashGuard.install();
            }
        });
        install("ServiceCacheHook", new Runnable() {
            @Override
            public void run() {
                ServiceCacheHook.install();
            }
        });
        // 必须在 sCache 换绑之后：清掉 ActivityTaskManager/ActivityClient 的
        // 静态 controller 缓存，生命周期上报与 finish 重建时才必经桥接 binder。
        install("ActivityClientHook", new Runnable() {
            @Override
            public void run() {
                ActivityClientHook.install();
            }
        });
        install("IoRedirect", new Runnable() {
            @Override
            public void run() {
                IoRedirect.install(ctx);
            }
        });
        install("ServiceManagerHook", new Runnable() {
            @Override
            public void run() {
                ServiceManagerHook.install();
            }
        });
        install("AmHook", new Runnable() {
            @Override
            public void run() {
                AmHook.install();
            }
        });
        install("PmCacheInvalidator", new Runnable() {
            @Override
            public void run() {
                PmCacheInvalidator.install();
            }
        });
        install("WindowSessionHook", new Runnable() {
            @Override
            public void run() {
                WindowSessionHook.install();
            }
        });
        install("CloneRuntime", new Runnable() {
            @Override
            public void run() {
                com.minimundo.next.clone.CloneRuntime.install(ctx);
            }
        });
        install("prepareProcessIdentity", new Runnable() {
            @Override
            public void run() {
                com.minimundo.next.clone.CloneRuntime.prepareProcessIdentity(ctx);
            }
        });
        Log.i(TAG, "engine bootstrapped, process=" + VIdentity.processName()
                + " hooks=" + sHookOk + "/" + sHookTried
                + " proc=" + com.minimundo.next.clone.TargetProcess.detail());
    }

    private static int sHookOk;
    private static int sHookTried;

    private static void install(String name, Runnable task) {
        LogCapture.event("hook-begin " + name);
        sHookTried++;
        long start = android.os.SystemClock.elapsedRealtime();
        try {
            task.run();
            sHookOk++;
            // 逐项打耗时：现场"卡在某个 hook 里"与"hook 失败"表现完全不同，
            // 只有逐项时间戳才能区分（120ms 以上标 W，便于扫日志）。
            long cost = android.os.SystemClock.elapsedRealtime() - start;
            if (cost >= 120) {
                Log.w(TAG, "hook " + name + " slow: " + cost + "ms");
            } else {
                Log.i(TAG, "hook " + name + " ok: " + cost + "ms");
            }
        } catch (Throwable t) {
            Log.e(TAG, name + " failed", t);
        }
    }
}
