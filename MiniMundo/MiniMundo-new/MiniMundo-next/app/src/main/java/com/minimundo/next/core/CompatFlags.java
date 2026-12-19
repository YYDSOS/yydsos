package com.minimundo.next.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 兼容/诊断开关。
 *
 * <p>克隆进程里有些子系统会改变进程的外部特征（子进程、线程名、默认
 * UncaughtExceptionHandler、系统服务代理），目标若做了针对性自检就可能被识别。
 * 这些子系统默认全开，出问题时可以在「设置 - 兼容」里逐项关掉，二分定位是哪
 * 一项触发了目标的行为。</p>
 *
 * <p>开关在进程启动时读取并缓存，切换后需要重启应用（从最近任务划掉）才生效。
 * 读写失败一律回落到默认值，绝不影响主流程。</p>
 */
public final class CompatFlags {

    private static final String PREFS = "mm_compat";

    /** 运行日志落盘：会在进程内起 {@code logcat} 子进程 + {@code mm-logcat} 线程。 */
    public static final String KEY_LOGCAT = "logcat";

    /** 崩溃兜底：替换 {@code Thread.setDefaultUncaughtExceptionHandler}。 */
    public static final String KEY_CRASH_GUARD = "crash_guard";

    /** 主线程看门狗：常驻 {@code mm-watch} 线程。 */
    public static final String KEY_WATCHDOG = "watchdog";

    /** 安装器钩子：包装 {@code IPackageInstaller} 返回值。 */
    public static final String KEY_INSTALLER_HOOK = "installer_hook";

    private static final java.util.Map<String, Boolean> CACHE = new ConcurrentHashMap<>();

    private CompatFlags() {
    }

    public static boolean logCapture() {
        return get(KEY_LOGCAT);
    }

    public static boolean logCapture(Context context) {
        return get(context, KEY_LOGCAT);
    }

    public static boolean crashGuard() {
        return get(KEY_CRASH_GUARD);
    }

    public static boolean watchdog() {
        return get(KEY_WATCHDOG);
    }

    public static boolean installerHook() {
        return get(KEY_INSTALLER_HOOK);
    }

    /** 读开关（默认开）。首次读取后缓存，避免高频路径反复碰 SharedPreferences。 */
    public static boolean get(String key) {
        return get(Engine.context(), key);
    }

    private static boolean get(Context ctx, String key) {
        Boolean cached = CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        boolean value = true;
        try {
            if (ctx != null) {
                value = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getBoolean(key, true);
                CACHE.put(key, value);
            }
        } catch (Throwable ignored) {
        }
        return value;
    }

    /** 写开关（宿主进程设置页调用）。 */
    public static void set(Context ctx, String key, boolean value) {
        CACHE.put(key, value);
        try {
            SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            p.edit().putBoolean(key, value).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 丢弃缓存（设置页保存后调用，保证同一进程内后续读取是新值）。 */
    public static void invalidate() {
        CACHE.clear();
    }
}
