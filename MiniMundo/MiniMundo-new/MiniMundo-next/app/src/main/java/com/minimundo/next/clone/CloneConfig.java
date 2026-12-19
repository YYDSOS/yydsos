package com.minimundo.next.clone;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;

/**
 * 克隆配置读取与持久化。
 *
 * <p>默认目标来自 AndroidManifest 的 {@code mm.clone.package}，首次启动后
 * 用户可以在宿主选择页切换，选择结果写入 SharedPreferences，后续启动优先
 * 使用用户选择。{@code mm.clone.auto_launch=true} 时，配置有效就直接交接
 * 到目标；否则停在选择页。</p>
 */
public final class CloneConfig {

    private static final String TAG = "MiniMundo";

    /** meta-data key：目标 app 的包名。 */
    public static final String META_PACKAGE = "mm.clone.package";

    /** meta-data key：是否在宿主启动后自动拉起目标（默认 true）。 */
    public static final String META_AUTO_LAUNCH = "mm.clone.auto_launch";

    /**
     * meta-data key：是否放行目标只读真实公共外存（/sdcard 顶层，
     * Android/data|obb|media 仍隔离）。默认 true 兼容文件浏览类应用；
     * 收紧为 false 后外存读也走沙箱重定向。
     */
    public static final String META_PUBLIC_MEDIA_READ = "mm.clone.public_media_read";

    private static final String PREFS = "mm_clone";
    private static final String KEY_TARGET = "target";
    private static final String KEY_AUTO_LAUNCH = "auto_launch";
    private static final String KEY_PUBLIC_MEDIA_READ = "public_media_read";

    /** 模板占位包名：视同未配置。 */
    private static final String PLACEHOLDER = "com.example.target";

    private static volatile String sTarget;
    private static volatile boolean sAutoLaunch = true;
    private static volatile boolean sPublicMediaRead = true;

    /**
     * 目标 Activity 真启动计数：占坑壳重定向成功一次加一（含 startActivities
     * 数组）。ExceptionProbe 用它区分"onCreate 内转跳下一页的正常 finish"
     * （闪屏页设计如此，重放会重复初始化/启动）与"吞异常 finish"。
     */
    private static final java.util.concurrent.atomic.AtomicInteger sActivityStarts =
            new java.util.concurrent.atomic.AtomicInteger();

    public static void noteTargetActivityStart() {
        sActivityStarts.incrementAndGet();
    }

    public static int targetActivityStarts() {
        return sActivityStarts.get();
    }
    /** 上一次已打印的配置指纹；热路径重复 load 时不重复打日志。 */
    private static volatile String sLastLogged;

    /**
     * 清单 meta-data 进程内恒定，只解析一次并缓存——load 在 launch 热路径上
     * 被反复调用（ensureLoaded/launchNonBlocking），此前每次都走
     * getApplicationInfo(GET_META_DATA) 的 PMS IPC，全部落在主线程。
     */
    private static volatile boolean sMetaLoaded;
    private static volatile String sMetaTarget;
    private static volatile boolean sMetaAuto = true;
    private static volatile boolean sMetaPublicMediaRead = true;

    private CloneConfig() {
    }

    /** 读取宿主清单 + 用户选择；无配置或包名非法时保持关闭（无目标模式）。 */
    public static synchronized void load(Context ctx) {
        if (ctx == null) {
            return;
        }
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            boolean hasSaved = prefs.contains(KEY_TARGET);
            String saved = sanitize(prefs.getString(KEY_TARGET, null));
            boolean prefsAuto = prefs.getBoolean(KEY_AUTO_LAUNCH, true);
            boolean prefsMedia = prefs.getBoolean(KEY_PUBLIC_MEDIA_READ, true);

            // meta-data 只在首次解析（PMS IPC），后续 load 只读 prefs。
            if (!sMetaLoaded) {
                String metaTarget = null;
                boolean metaAuto = true;
                boolean metaMedia = true;
                try {
                    ApplicationInfo ai = ctx.getPackageManager()
                            .getApplicationInfo(ctx.getPackageName(), PackageManager.GET_META_DATA);
                    Bundle meta = ai.metaData;
                    if (meta != null) {
                        metaTarget = sanitize(meta.getString(META_PACKAGE));
                        metaAuto = meta.getBoolean(META_AUTO_LAUNCH, true);
                        metaMedia = meta.getBoolean(META_PUBLIC_MEDIA_READ, true);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "clone meta-data unavailable", t);
                }
                sMetaTarget = metaTarget;
                sMetaAuto = metaAuto;
                sMetaPublicMediaRead = metaMedia;
                sMetaLoaded = true;
            }

            sAutoLaunch = prefs.contains(KEY_AUTO_LAUNCH) ? prefsAuto : sMetaAuto;
            sPublicMediaRead = prefs.contains(KEY_PUBLIC_MEDIA_READ)
                    ? prefsMedia : sMetaPublicMediaRead;
            String chosen = hasSaved ? saved : sMetaTarget;
            if (chosen != null && !chosen.equals(ctx.getPackageName())) {
                sTarget = chosen;
            } else {
                sTarget = null;
            }
            // load 在 launch 热路径上被反复调用，配置未变时不重复打日志。
            String sig = sTarget + '|' + saved + '|' + sAutoLaunch + '|' + sPublicMediaRead;
            if (!sig.equals(sLastLogged)) {
                sLastLogged = sig;
                if (sTarget != null) {
                    Log.i(TAG, "clone config: target=" + sTarget
                            + " autoLaunch=" + sAutoLaunch
                            + " (source=" + (hasSaved ? "prefs" : "manifest") + ")");
                } else {
                    Log.i(TAG, "clone config: no target (manifest=" + sMetaTarget
                            + ", saved=" + saved + ")");
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "clone config unavailable", t);
        }
    }

    /** 是否处于单插件克隆模式。 */
    public static boolean enabled() {
        return sTarget != null;
    }

    public static String target() {
        return sTarget;
    }

    public static boolean autoLaunch() {
        return sAutoLaunch;
    }

    /** 是否放行目标只读真实公共外存（默认 true，可经 prefs/meta-data 收紧）。 */
    public static boolean isPublicMediaRead() {
        return sPublicMediaRead;
    }

    /** 保存用户选择的目标；返回目标是否发生变化。 */
    public static synchronized boolean setTarget(Context ctx, String pkg) {
        String clean = sanitize(pkg);
        String old = sTarget;
        sTarget = clean;
        if (ctx != null) {
            // 目标切换后紧接着会拉起 :target 进程，必须同步落盘，
            // 否则新进程可能读到旧目标。
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_TARGET, clean).commit();
        }
        Log.i(TAG, "clone target changed: " + old + " -> " + clean);
        return old == null ? clean != null : !old.equals(clean);
    }

    public static synchronized void setAutoLaunch(Context ctx, boolean auto) {
        sAutoLaunch = auto;
        if (ctx != null) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_AUTO_LAUNCH, auto).commit();
        }
    }

    private static String sanitize(String raw) {
        if (raw == null) {
            return null;
        }
        String v = raw.trim();
        if (v.isEmpty() || "changeme".equalsIgnoreCase(v)
                || PLACEHOLDER.equalsIgnoreCase(v)) {
            return null;
        }
        return v;
    }
}
