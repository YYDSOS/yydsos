package com.minimundo.next.clone;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.util.Log;

import com.minimundo.next.core.Engine;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 目标 Activity 信息仓库（合并 IntentRedirector / CloneInstrumentation
 * 两处各自的按类名缓存，P1-7）。
 *
 * <p>此前两处各自维护 {@code 类名 -> ActivityInfo} 缓存，缓存未命中时都
 * 走一次 {@code getPackageInfo(GET_ACTIVITIES)} 再线性扫描——同一次冷启动
 * 最多重复两次全量 IPC。本仓库进程内只做一次 IPC，把目标清单的完整
 * Activity 表建成映射，此后所有查询 O(1) 命中。</p>
 *
 * <p>解析失败（目标未装/被卸）记为空表，避免反复触发 IPC；目标切换时由
 * {@link CloneRuntime#reset()} 调 {@link #reset()} 清表重建。</p>
 */
final class TargetActivities {

    private static final String TAG = "MiniMundo";

    /** 目标 Activity 类名 -> ActivityInfo；null 表示尚未解析。 */
    private static volatile Map<String, ActivityInfo> sTable;

    private TargetActivities() {
    }

    /** 目标 Activity 类名 -> ActivityInfo；未注册/解析失败返回 null。 */
    static ActivityInfo info(String targetClass) {
        Map<String, ActivityInfo> table = table();
        return table != null ? table.get(targetClass) : null;
    }

    private static Map<String, ActivityInfo> table() {
        Map<String, ActivityInfo> t = sTable;
        if (t != null) {
            return t;
        }
        synchronized (TargetActivities.class) {
            if (sTable != null) {
                return sTable;
            }
            Context host = Engine.context();
            String target = CloneConfig.target();
            if (host == null || target == null) {
                return null;
            }
            try {
                VirtualPackageStore store = new VirtualPackageStore(host);
                if (store.isVirtual(target)) {
                    VirtualPackageParser.VirtualManifest manifest =
                            VirtualComponentResolver.load(store, target);
                    if (manifest != null) {
                        sTable = new ConcurrentHashMap<>(manifest.activityMap);
                        return sTable;
                    }
                    // A damaged virtual APK must not fall through to an installed copy.
                    return null;
                }
                PackageInfo pi = host.getPackageManager().getPackageInfo(
                        target, PackageManager.GET_ACTIVITIES);
                if (pi.activities == null) {
                    sTable = Collections.emptyMap();
                    return sTable;
                }
                Map<String, ActivityInfo> m = new ConcurrentHashMap<>();
                for (ActivityInfo info : pi.activities) {
                    if (info != null && info.name != null) {
                        m.put(info.name, info);
                    }
                }
                sTable = m;
                Log.i(TAG, "target activity table resolved: " + m.size() + " entries");
                return m;
            } catch (Throwable tr) {
                Log.w(TAG, "resolve target activities failed", tr);
                sTable = Collections.emptyMap();
                return sTable;
            }
        }
    }

    /** 目标切换时清表（CloneRuntime.reset 调用）。 */
    static void reset() {
        sTable = null;
    }
}
