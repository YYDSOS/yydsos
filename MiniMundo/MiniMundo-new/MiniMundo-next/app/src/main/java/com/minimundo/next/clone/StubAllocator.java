package com.minimundo.next.clone;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;

/**
 * Activity 占坑分配器：同一目标类固定复用同一坑位，池满时回收最久未用项。
 *
 * <p>分配表是进程内的，而 AMS 里的 ActivityRecord/Task 跨进程存活：目标进程被
 * 重建后，AMS 仍持有旧进程分配的坑位记录（如启动页占着 Stub4）。新进程里若无
 * 人记得这件事，从零分配会把同一个坑位再分给另一个目标 Activity，AMS 判定
 * "目标已在栈顶"只投递 onNewIntent，页面不创建——表现为点图标闪一下就回桌面
 * （ru.maximoff.apktool 现场：SplashActivity 的坑位被 MainActivity 复用，
 * DELIVERED_TO_TOP 投给正在 finish 的启动页）。首次分配前用 {@link
 * #seedFromRunningTasks()} 把 AMS 里已占用的坑位读回来。</p>
 */
public final class StubAllocator {

    private static final String TAG = "MiniMundo";

    /**
     * standard/singleTop 池：系统按普通任务栈行为处理，singleTop 由
     * Intent flag 在同一个 stub 上实现。
     */
    private static final String[] STANDARD = {
            "com.minimundo.next.clone.CloneStubActivity",
            "com.minimundo.next.clone.CloneStubActivity$Stub1",
            "com.minimundo.next.clone.CloneStubActivity$Stub2",
            "com.minimundo.next.clone.CloneStubActivity$Stub3",
    };

    /** singleTask 池：清单里各自声明 launchMode + 独立 taskAffinity。 */
    private static final String[] SINGLE_TASK = {
            "com.minimundo.next.clone.CloneStubActivity$Stub4",
            "com.minimundo.next.clone.CloneStubActivity$Stub5",
    };

    /** singleInstance 池：独立任务栈，每个坑位一个 affinity。 */
    private static final String[] SINGLE_INSTANCE = {
            "com.minimundo.next.clone.CloneStubActivity$Stub6",
            "com.minimundo.next.clone.CloneStubActivity$Stub7",
    };

    private static final String[] POOL = concat(STANDARD, SINGLE_TASK, SINGLE_INSTANCE);

    private static final LinkedHashMap<String, String> TARGET_TO_STUB =
            new LinkedHashMap<>(16, 0.75f, true);

    /** 从 AMS 读回的已占用坑位（本次进程还没见过对应目标类时也要避开）。 */
    private static final Set<String> RESERVED = new HashSet<>();

    /** 只在首次分配时扫描一次 AMS；context 未就绪时保持 false 以便重试。 */
    private static boolean sSeeded;

    private StubAllocator() {
    }

    public static synchronized String allocate(String targetActivityClass) {
        return allocate(targetActivityClass, 0);
    }

    /**
     * 按目标 launchMode 从对应池分配坑位。standard/singleTop 共用标准池，
     * singleTask/singleInstance 使用清单里带独立 affinity 的坑位，避免
     * 多个目标 Activity 被折叠进同一个任务栈。
     */
    public static synchronized String allocate(String targetActivityClass, int launchMode) {
        seedFromRunningTasks();
        String key = key(targetActivityClass);
        String existing = TARGET_TO_STUB.get(key);
        if (existing != null) {
            return existing;
        }
        String chosen = pick(poolFor(launchMode));
        TARGET_TO_STUB.put(key, chosen);
        return chosen;
    }

    /**
     * 分配表按「目标包/类名」索引：不同目标常有同名 Activity（.MainActivity），
     * 只按类名会把两个目标的启动折叠到同一个坑位上。
     */
    private static String key(String targetActivityClass) {
        String target = CloneConfig.target();
        return target != null ? target + "/" + targetActivityClass : targetActivityClass;
    }

    /**
     * 把 AMS 里仍存活的坑位读回来：任务 baseIntent 的组件是坑位类，真实目标
     * 类在 {@link IntentRedirector#EXTRA_REAL_INTENT} 里。两条信息都有时直接
     * 恢复"目标类 → 坑位"映射；只有坑位类时退化为纯占位标记，保证不会再分给
     * 别的目标 Activity。
     */
    private static void seedFromRunningTasks() {
        if (sSeeded) {
            return;
        }
        Context ctx = com.minimundo.next.core.Engine.context();
        if (ctx == null) {
            // engine 还没 attach：下次分配再试。
            return;
        }
        sSeeded = true;
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(
                    Context.ACTIVITY_SERVICE);
            if (am == null) {
                return;
            }
            for (ActivityManager.AppTask task : am.getAppTasks()) {
                try {
                    ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                    Intent base = info != null ? info.baseIntent : null;
                    ComponentName cn = base != null ? base.getComponent() : null;
                    if (cn == null || !isStubClass(cn.getClassName())) {
                        continue;
                    }
                    String stub = cn.getClassName();
                    markReserved(stub);
                    String target = realTargetKey(base);
                    if (target != null) {
                        TARGET_TO_STUB.put(target, stub);
                        Log.i(TAG, "stub in use: " + stub + " -> " + target);
                    } else {
                        Log.i(TAG, "stub in use: " + stub);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "stub task read failed", t);
                }
            }
        } catch (Throwable t) {
            // 扫描失败不占用标记：后续分配重试。
            sSeeded = false;
            Log.w(TAG, "stub seed failed", t);
        }
    }

    /** 外壳 Intent 里负着的真实目标组件（包/类），与 {@link #key} 同构；读不到返回 null。 */
    private static String realTargetKey(Intent base) {
        try {
            base.setExtrasClassLoader(StubAllocator.class.getClassLoader());
            Object extra = base.getParcelableExtra(IntentRedirector.EXTRA_REAL_INTENT);
            if (extra instanceof Intent) {
                ComponentName cn = ((Intent) extra).getComponent();
                if (cn != null) {
                    return cn.getPackageName() + "/" + cn.getClassName();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "stub real target read failed", t);
        }
        return null;
    }

    private static String[] poolFor(int launchMode) {
        switch (launchMode) {
            case android.content.pm.ActivityInfo.LAUNCH_SINGLE_TASK:
                return SINGLE_TASK;
            case android.content.pm.ActivityInfo.LAUNCH_SINGLE_INSTANCE:
                return SINGLE_INSTANCE;
            default:
                return STANDARD;
        }
    }

    /** 池内第一个空闲坑位；池满时回收最久未用项（优先不动 AMS 已占用的）。 */
    static String pick(String[] pool) {
        for (String stub : pool) {
            if (!TARGET_TO_STUB.containsValue(stub) && !RESERVED.contains(stub)) {
                return stub;
            }
        }
        String victimKey = null;
        String victimStub = null;
        String reservedVictimKey = null;
        String reservedVictimStub = null;
        for (java.util.Map.Entry<String, String> entry : TARGET_TO_STUB.entrySet()) {
            if (!contains(pool, entry.getValue())) {
                continue;
            }
            if (RESERVED.contains(entry.getValue())) {
                if (reservedVictimKey == null) {
                    reservedVictimKey = entry.getKey();
                    reservedVictimStub = entry.getValue();
                }
                continue;
            }
            victimKey = entry.getKey();
            victimStub = entry.getValue();
            break;
        }
        if (victimKey != null) {
            TARGET_TO_STUB.remove(victimKey);
            return victimStub;
        }
        if (reservedVictimKey != null) {
            // 整池都被 AMS 占用：只能回收，否则无坑可用。
            TARGET_TO_STUB.remove(reservedVictimKey);
            RESERVED.remove(reservedVictimStub);
            return reservedVictimStub;
        }
        // 理论上不可达（池非空，且未记录任何目标）。
        return pool[0];
    }

    /** 标记坑位已被 AMS 里存活的任务占用（跨进程分配记录恢复，见类注释）。 */
    static void markReserved(String stub) {
        RESERVED.add(stub);
    }

    private static boolean contains(String[] pool, String value) {
        for (String item : pool) {
            if (item.equals(value)) {
                return true;
            }
        }
        return false;
    }

    private static String[] concat(String[]... groups) {
        int size = 0;
        for (String[] group : groups) {
            size += group.length;
        }
        String[] all = new String[size];
        int at = 0;
        for (String[] group : groups) {
            System.arraycopy(group, 0, all, at, group.length);
            at += group.length;
        }
        return all;
    }

    public static boolean isStubClass(String className) {
        return contains(POOL, className);
    }
}
