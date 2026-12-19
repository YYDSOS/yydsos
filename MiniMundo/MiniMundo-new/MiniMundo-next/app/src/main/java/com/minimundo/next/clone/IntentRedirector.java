package com.minimundo.next.clone;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.util.Log;

/**
 * 目标 Intent <-> 占坑 Intent 的双向改写。
 *
 * <p>方向一（拦请求）：目标的任何 Activity 启动，都要先变成宿主自己的一个 stub，
 * AMS 才肯放行——{@link #redirect} 负责这一步，把真实目标 Intent 作为 extra 塞进
 * 外壳。方向二（换记录）：事务抵达 ActivityThread 时再把它抠出来还原给系统——
 * {@link #extractRealIntent}。这套"包一层皮带过安检再拆开"的手法，Solo 的
 * IntentRedirector 与 Mundo 的 c10 binder bundle 是同一个思路。</p>
 */
public final class IntentRedirector {

    /** 外壳里承载真实目标 Intent 的 extra key。 */
    public static final String EXTRA_REAL_INTENT = "mm.clone.real_intent";

    /** 服务外壳里承载真实目标 Intent 的 extra key（与 Activity 区分，避免混淆）。 */
    public static final String EXTRA_REAL_SERVICE = "mm.clone.real_service";

    /**
     * 事务桥判定该启动来自上一个目标（切换目标后的残留请求）时写入外壳；
     * 壳看到此标记直接进失败页，按当前目标语义已无类可加载。
     */
    public static final String EXTRA_LAUNCH_STALE = "mm.clone.launch_stale";

    /**
     * 事务桥判定目标"启动即自行退出"形成循环（同一组件短时间连续换绑多次）
     * 时写入外壳；壳看到此标记直接进失败页并停止重发，避免无限重启。
     */
    public static final String EXTRA_LAUNCH_THROTTLED = "mm.clone.launch_throttled";

    private IntentRedirector() {
    }

    /** Intent 指向的组件类是否是本克隆的占坑壳。 */
    public static boolean isStubIntent(Intent intent) {
        ComponentName cn = intent != null ? intent.getComponent() : null;
        if (cn == null) {
            return false;
        }
        String className = cn.getClassName();
        return StubAllocator.isStubClass(className)
                || ServiceAllocator.isStubClass(className)
                || JobAllocator.isStubClass(className);
    }

    /**
     * 把真实目标 Intent 改写成宿主进程内的占坑 Intent。
     *
     * @param host      宿主 Context（用于拿到宿主包名作为外壳的包）。
     * @param realIntent 指向目标 app 组件的原始 Intent。
     * @return 组件指向某个 stub、并把 realIntent 负在 extra 里的外壳 Intent。
     */
    public static Intent redirect(Context host, Intent realIntent) {
        String targetClass = realIntent.getComponent() != null
                ? realIntent.getComponent().getClassName()
                : "dot";
        ActivityInfo info = findActivityInfo(host, targetClass);
        int launchMode = info != null ? info.launchMode : ActivityInfo.LAUNCH_MULTIPLE;
        return buildStub(host, realIntent, targetClass, launchMode);
    }

    /**
     * 仅当组件确为目标 Activity 时才改写成占坑壳，否则返回 null。
     *
     * <p>AMS 拦截路径专用：目标 app 也可能对 receiver/service 组件发
     * startActivity/PendingIntent，盲改会把广播入口换成一个 Activity 壳，
     * 系统真按 activity 拉起（凭空多一个页面，广播本身也丢了）。清单表
     * 与 PMS 双向确认是 activity 才重定向。</p>
     */
    public static Intent redirectIfActivity(Context host, Intent realIntent) {
        if (!CloneConfig.enabled() || realIntent == null) {
            return null;
        }
        ComponentName cn = realIntent.getComponent();
        if (cn == null || !CloneConfig.target().equals(cn.getPackageName())) {
            return null;
        }
        String targetClass = cn.getClassName();
        ActivityInfo info = findActivityInfo(host, targetClass);
        if (info == null) {
            Log.i("MiniMundo", "skip redirect, not a target activity: " + targetClass);
            return null;
        }
        return buildStub(host, realIntent, targetClass, info.launchMode);
    }

    private static Intent buildStub(Context host, Intent realIntent, String targetClass,
                                    int launchMode) {
        String stubClass = StubAllocator.allocate(targetClass, launchMode);
        Log.i("MiniMundo", "stub allocated: " + targetClass + " -> " + stubClass
                + " mode=" + launchMode);

        Intent stub = new Intent(realIntent);
        stub.setComponent(new ComponentName(host.getPackageName(), stubClass));
        // 目标原有 extras 全部保留，外加一份真实目标 Intent 供事务层还原。
        stub.putExtra(EXTRA_REAL_INTENT, realIntent);

        // 外壳需要 NEW_TASK 才能在 Application 上下文启动；同时保留目标原始
        // flag（如 CLEAR_TOP），避免还原后语义丢失。
        stub.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        applyLaunchModeFlags(stub, launchMode);
        return stub;
    }

    private static ActivityInfo findActivityInfo(Context host, String targetClass) {
        if (targetClass == null || "dot".equals(targetClass)) {
            return null;
        }
        ActivityInfo info = TargetActivities.info(targetClass);
        if (info != null) {
            return info;
        }
        // 宿主进程（选择界面/自动启动）里目标 Activity 表可能还没建
        // （Engine.context() 未就绪），直接问 PMS 拿这一条，顺带确认
        // 组件确实是 activity——receiver/service 组件在这里返回 null。
        String target = CloneConfig.target();
        if (host != null && target != null) {
            try {
                return host.getPackageManager().getActivityInfo(
                        new ComponentName(target, targetClass), 0);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void applyLaunchModeFlags(Intent stub, int mode) {
        // 坑位本身在清单里已按 launchMode 分成 standard/singleTask/
        // singleInstance 三个池（各自 taskAffinity）。这里补 flag 只负责
        // 复用与回栈语义，避免把 singleTask 目标塞进普通任务栈。
        switch (mode) {
            case ActivityInfo.LAUNCH_SINGLE_TOP:
                stub.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
                break;
            case ActivityInfo.LAUNCH_SINGLE_TASK:
                stub.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                break;
            case ActivityInfo.LAUNCH_SINGLE_INSTANCE:
                stub.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                break;
            default:
                break;
        }
    }

    /** 从外壳 Intent 里取回真实目标 Intent。 */
    public static Intent extractRealIntent(Intent stub) {
        if (stub == null) {
            return null;
        }
        // 外壳 extras 的读取端 classloader 必须先指目标 CL——stub 的
        // EXTRA_REAL_INTENT 是 Parcel 反序列化产物，其嵌套 Parcelable（目标
        // 自有类）在还原瞬间就要用目标 CL；否则 BootClassLoader 查不到会抛
        // ClassNotFoundException。
        try {
            ApkLoader.Loaded loaded = CloneRuntime.loaded();
            if (loaded != null && loaded.classLoader != null) {
                stub.setExtrasClassLoader(loaded.classLoader);
            }
        } catch (Throwable ignored) {
        }
        try {
            Intent real = stub.getParcelableExtra(EXTRA_REAL_INTENT);
            if (real != null) {
                try {
                    ApkLoader.Loaded loaded = CloneRuntime.loaded();
                    if (loaded != null && loaded.classLoader != null) {
                        real.setExtrasClassLoader(loaded.classLoader);
                    }
                } catch (Throwable ignored) {
                }
                return real;
            }
        } catch (Throwable t) {
            // 目标装载失败时 extras 里的目标 Parcelable 没有可用 CL，
            // 反序列化会抛 BadParcelableException；交给调用方走失败页。
            Log.w("MiniMundo", "read real intent failed", t);
        }
        return stub;
    }

    /**
     * 把真实目标 Service 的 Intent 改写成宿主进程内的占坑 Service Intent。
     *
     * <p>与 Activity 外壳同构，但 Service 不需要 {@code NEW_TASK}（它没有任务栈），
     * 因此不额外加 flag，保留目标原始 flag 语义。</p>
     */
    public static Intent redirectService(Context host, Intent realIntent) {
        String targetClass = realIntent.getComponent() != null
                ? realIntent.getComponent().getClassName()
                : "dot";
        String stubClass = ServiceAllocator.allocate(targetClass);

        Intent stub = new Intent(realIntent);
        stub.setComponent(new ComponentName(host.getPackageName(), stubClass));
        // data 携带目标服务类名。Intent.filterEquals 比较忽略 extras——
        // 两个不同目标服务若分到同一坑位 stub 类，重定向 intent 完全相同，
        // AMS 会复用同一个 ServiceRecord，第二次 bind 直接返回第一次的 binder，
        // 客户端 asInterface 后 enforceInterface 失败（"Binder invocation to an
        // incorrect interface"），客户端会拿到另一服务的 binder 并崩溃。
        // data 参与 filterEquals，不同目标各自持有 ServiceRecord。
        stub.setData(android.net.Uri.parse("mmstub://" + targetClass));
        stub.putExtra(EXTRA_REAL_SERVICE, realIntent);
        return stub;
    }

    /** Intent 指向的 Service 组件类是否是本克隆的服务占坑壳。 */
    public static boolean isServiceStubIntent(Intent intent) {
        ComponentName cn = intent != null ? intent.getComponent() : null;
        if (cn == null) {
            return false;
        }
        return ServiceAllocator.isStubClass(cn.getClassName());
    }

    /** 从服务外壳 Intent 里取回真实目标 Service Intent。 */
    public static Intent extractRealService(Intent stub) {
        if (stub == null) {
            return null;
        }
        // 与 extractRealIntent 同理：service 链（onStart/onBind）的
        // real intent 也必须带目标 CL。
        try {
            ApkLoader.Loaded loaded = CloneRuntime.loaded();
            if (loaded != null && loaded.classLoader != null) {
                stub.setExtrasClassLoader(loaded.classLoader);
            }
        } catch (Throwable ignored) {
        }
        try {
            Intent real = stub.getParcelableExtra(EXTRA_REAL_SERVICE);
            if (real != null) {
                try {
                    ApkLoader.Loaded loaded = CloneRuntime.loaded();
                    if (loaded != null && loaded.classLoader != null) {
                        real.setExtrasClassLoader(loaded.classLoader);
                    }
                } catch (Throwable ignored) {
                }
                return real;
            }
        } catch (Throwable t) {
            Log.w("MiniMundo", "read real service intent failed", t);
        }
        return stub;
    }

    /** 用于日志的简短描述。 */
    public static String describe(Intent intent) {
        if (intent == null) {
            return "null";
        }
        ComponentName cn = intent.getComponent();
        return (cn != null ? cn.flattenToShortString() : intent.getAction()) + " flags=0x"
                + Integer.toHexString(intent.getFlags());
    }
}
