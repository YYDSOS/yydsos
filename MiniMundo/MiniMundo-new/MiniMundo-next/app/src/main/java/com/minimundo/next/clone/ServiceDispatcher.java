package com.minimundo.next.clone;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import com.minimundo.next.core.Engine;
import com.minimundo.next.core.IoRedirect;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 目标 Service 生命周期驱动（对齐 Mundo {@code c90.mo457F} 的服务分发）。
 *
 * <p>占坑壳 {@link CloneStubService} 的生命周期回调全部转发到这里：按真实目标组件类
 * 实例化目标 Service、注入宿主侧的 base context（含 {@link CloneContext} 外部目录
 * 修正）与目标 Application，然后按需调用 {@code onCreate/onStartCommand/onBind/
 * onUnbind/onDestroy}。同一目标类在进程内复用同一实例——与系统对 Service 的单例
 * 语义一致。</p>
 */
public final class ServiceDispatcher {

    private static final String TAG = "MiniMundo";

    /**
     * 目标 Service 类名 -> 已建实例。并发容器：onStart/onBind（类锁 obtain）与
     * onDestroy（框架回调线程）可能同时到达，HashMap 混用两把锁曾存在并发
     * 修改风险——统一为 ConcurrentHashMap 后仅实例创建段保留类锁。
     */
    private static final ConcurrentHashMap<String, Service> INSTANCES =
            new ConcurrentHashMap<>();

    /**
     * 目标类 -> 建实例用的锁。
     *
     * <p>早先是 {@code synchronized} 的静态方法，锁的是整个类：一个目标 Service 的
     * {@code onCreate} 还没跑完，另一条线程（比如 AMS 下发的 {@code onBind}）就得等，
     * 而 onCreate 里常常又要回调 AMS——锁跨着 binder 往返，主线程一堵就是十几秒
     * （logs13 里启动后 15s 无日志、BlockMonitor 判 ANR）。改成每目标一把锁，
     * 保持"同类单实例"语义，互不相干的服务不再互相等。</p>
     */
    private static final ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock> LOCKS =
            new ConcurrentHashMap<>();

    /** 非主线程等锁上限（真死锁的最后手段）。 */
    private static final long LOCK_WAIT_MS = 15_000L;

    /** 主线程等锁上限：必须远小于系统 5s 的 input ANR 阈值。 */
    private static final long MAIN_THREAD_LOCK_WAIT_MS = 2_500L;

    /** stub 类名 -> 当前承载的目标 Service 类名（onDestroy 时无 Intent 可供反查）。 */
    private static final Map<String, String> STUB_HOSTS = new ConcurrentHashMap<>();

    private ServiceDispatcher() {
    }

    public static int onStart(Service stub, Intent stubIntent, int flags, int startId) {
        Intent real = IntentRedirector.extractRealService(stubIntent);
        Service svc = obtain(stub, real);
        if (svc == null) {
            return Service.START_NOT_STICKY;
        }
        try {
            return svc.onStartCommand(real, flags, startId);
        } catch (Throwable t) {
            Log.w(TAG, "target onStartCommand failed: " + t);
            return Service.START_NOT_STICKY;
        }
    }

    public static IBinder onBind(Service stub, Intent stubIntent) {
        Intent real = IntentRedirector.extractRealService(stubIntent);
        Service svc = obtain(stub, real);
        if (svc == null) {
            return null;
        }
        // 只有清单里声明 isolatedProcess 的 Service 才按 isolated 语义处理：
        // 真机上它跑在 9xxxx uid 的独立进程里，stat 宿主 dataDir 必失败。
        // 普通 Service 及其所在 app 的启动检查不受影响。
        boolean isolated = declaresIsolated(real);
        if (isolated) {
            IoRedirect.enterIsolatedWindow();
        }
        try {
            return svc.onBind(real);
        } catch (Throwable t) {
            Log.w(TAG, "target onBind failed: " + t);
            return null;
        } finally {
            if (isolated) {
                IoRedirect.exitIsolatedWindow();
            }
        }
    }

    /** 目标组件在清单里是否声明了 {@code android:isolatedProcess="true"}。 */
    private static boolean declaresIsolated(Intent real) {
        if (real == null || real.getComponent() == null) {
            return false;
        }
        ApkLoader.Loaded loaded = CloneRuntime.loaded();
        if (loaded == null) {
            return false;
        }
        try {
            android.content.pm.ServiceInfo si = loaded.virtualManifest != null
                    ? loaded.virtualManifest.serviceMap.get(real.getComponent().getClassName())
                    : loaded.pluginContext.getPackageManager()
                            .getServiceInfo(real.getComponent(), 0);
            // ServiceInfo.FLAG_ISOLATED_PROCESS 在部分 stub jar 里缺失，
            // 直接按 AOSP 常量值判断。
            return si != null && (si.flags & 0x00000002) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean onUnbind(Service stub, Intent stubIntent) {
        Intent real = IntentRedirector.extractRealService(stubIntent);
        Service svc = obtain(stub, real);
        if (svc == null) {
            return false;
        }
        try {
            return svc.onUnbind(real);
        } catch (Throwable t) {
            Log.w(TAG, "target onUnbind failed: " + t);
            return false;
        }
    }

    public static void onDestroy(Service stub) {
        String target = STUB_HOSTS.remove(stub.getClass().getName());
        if (target == null) {
            return;
        }
        Service svc = INSTANCES.get(target);
        if (svc == null || !INSTANCES.remove(target, svc)) {
            return;
        }
        try {
            svc.onDestroy();
            Log.i(TAG, "target service destroyed: " + target);
        } catch (Throwable t) {
            Log.w(TAG, "target onDestroy failed: " + t);
        }
    }

    /** 按真实 Intent 取（或建）目标 Service 实例；失败返回 null。 */
    private static Service obtain(Service stub, Intent real) {
        if (real == null || real.getComponent() == null) {
            Log.w(TAG, "service dispatch skipped: no real component");
            return null;
        }
        String target = real.getComponent().getClassName();
        STUB_HOSTS.put(stub.getClass().getName(), target);
        Service existing = INSTANCES.get(target);
        if (existing != null) {
            rebindToken(existing, stub);
            return existing;
        }
        java.util.concurrent.locks.ReentrantLock lock = lockFor(target);
        if (lock.isHeldByCurrentThread()) {
            // 重入：目标 Service 的 onCreate 里又启用了同一个 Service。这里不能
            // 再建一份（外层还没放进 INSTANCES），交回 null 让调用方按"暂不可用"
            // 处理，避免无限递归创建。
            Log.w(TAG, "service create reentered: " + target);
            return null;
        }
        boolean mainCaller = android.os.Looper.myLooper() == android.os.Looper.getMainLooper();
        long waitMs = mainCaller ? MAIN_THREAD_LOCK_WAIT_MS : LOCK_WAIT_MS;
        boolean locked;
        try {
            locked = lock.tryLock(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (!locked) {
            // 主线程绝不在这里排队等：等满 5s 就是 ANR 弹窗。
            Log.w(TAG, "service create skipped: lock busy for " + target + " ("
                    + (mainCaller ? "main thread" : "worker") + ", waited " + waitMs + "ms)");
            return null;
        }
        try {
            // 双检：等锁期间别的线程可能已经建好了。
            existing = INSTANCES.get(target);
            if (existing != null) {
                return existing;
            }
            return create(stub, real, target);
        } finally {
            lock.unlock();
        }
    }

    private static java.util.concurrent.locks.ReentrantLock lockFor(String target) {
        java.util.concurrent.locks.ReentrantLock lock = LOCKS.get(target);
        if (lock != null) {
            return lock;
        }
        java.util.concurrent.locks.ReentrantLock fresh =
                new java.util.concurrent.locks.ReentrantLock();
        java.util.concurrent.locks.ReentrantLock prior = LOCKS.putIfAbsent(target, fresh);
        return prior != null ? prior : fresh;
    }

    private static Service create(Service stub, Intent real, String target) {
        ApkLoader.Loaded loaded = CloneRuntime.loaded();
        if (loaded == null) {
            // 系统可由服务重启或 PendingIntent 冷拉起 :target；与 Activity 一样先完成
            // 目标 Application/Provider 装载，再创建组件。
            loaded = CloneRuntime.ensureLoaded();
        }
        if (loaded == null) {
            Log.w(TAG, "service dispatch skipped: clone runtime not ready");
            return null;
        }
        long t0 = com.minimundo.next.core.Perf.mark();
        try {
            Class<?> c = loaded.classLoader.loadClass(target);
            long t1 = com.minimundo.next.core.Perf.mark();
            Service svc = (Service) c.newInstance();
            long t2 = com.minimundo.next.core.Perf.mark();
            attachService(svc, loaded, target, stub);
            long t3 = com.minimundo.next.core.Perf.mark();
            // onCreate 常包含目标自己的重初始化（网络、dex、广告 SDK）：把它单独
            // 计时，卡顿归因才分得清"我们注入慢"与"目标自己慢"。
            svc.onCreate();
            long t4 = com.minimundo.next.core.Perf.mark();
            INSTANCES.put(target, svc);
            Log.i(TAG, "target service created: " + target
                    + " (load=" + msBetween(t0, t1)
                    + " init=" + msBetween(t1, t2)
                    + " attach=" + msBetween(t2, t3)
                    + " onCreate=" + msBetween(t3, t4) + "ms)");
            return svc;
        } catch (Throwable t) {
            Log.w(TAG, "target service create failed: " + target, t);
            return null;
        }
    }

    /** 复用实例时刷新壳 token，并保留旧壳到目标的销毁路由。 */
    static void rebindToken(Service svc, Service stub) {
        if (svc == null || stub == null) {
            return;
        }
        try {
            Object token = Reflect.get(stub, "mToken");
            if (token != null) {
                Reflect.set(svc, "mToken", token);
                Reflect.set(svc, "mClassName", stub.getClass().getName());
            }
        } catch (Throwable t) {
            Log.w(TAG, "service token rebind failed: " + t);
        }
    }

    private static long msBetween(long fromNanos, long toNanos) {
        return (toNanos - fromNanos) / 1_000_000L;
    }

    /**
     * 给目标 Service 注入宿主侧上下文。
     *
     * <p>不复用系统 {@code Service.attach}（需要 ActivityThread/token，且会走 AMS 注册），
     * 直接写字段：{@code mBase}（ContextWrapper，服务上下文）、{@code mApplication}
     * （目标 Application）、{@code mClassName}、{@code mThread} 与 {@code mActivityManager}
     * （供 {@code startForeground}/{@code stopSelf} 等用到 AMS 的调用透传）。base
     * context 用 {@link CloneContext} 包一层，把外部存储目录转到宿主。</p>
     *
     * <p>{@code mToken} 必须注入，且只能借壳实例的。AMS 侧
     * {@code setServiceForeground}/{@code stopServiceToken} 按 token 找
     * ServiceRecord——目标组件在 AMS 里没有 record（被派到壳组件上），token
     * 为 null 或自造都会挂；壳实例的 token 是系统 attach 时注入的壳
     * record，与其配对的 {@code mClassName} 也必须是壳类名（AMS 校验
     * {@code sr.name.getClassName.equals(className)}），壳 record 的
     * foregroundServiceType 掩码由清单预声明兜住 type 校验。</p>
     */
    static void attachService(Service svc, ApkLoader.Loaded loaded, String target, Service stub) {
        Context host = Engine.context();
        Context base = loaded.pluginContext;
        if (host != null) {
            base = new CloneContext(loaded.pluginContext, host);
        }
        Reflect.setAllInHierarchy(svc, "mBase", base);
        Reflect.setAllInHierarchy(svc, "mApplication", loaded.application);
        Reflect.set(svc, "mClassName", target);
        try {
            Reflect.set(svc, "mThread", ActivityThreadCompat.current());
        } catch (Throwable ignored) {
        }
        try {
            Reflect.set(svc, "mActivityManager", activityManagerService());
        } catch (Throwable ignored) {
        }
        if (stub != null) {
            rebindToken(svc, stub);
            Log.i(TAG, "service token borrowed from stub " + stub.getClass().getName());
        }
        if (host != null) {
            ContextIdentity.fixToHost(svc, loaded.hostPackage);
            // Service context 与 Application/Activity 同样包 CloneContext——
            // Service 链若漏包，getExternalFilesDir 会走原始 ContextImpl 现算
            // 真路径，触发 "Invalid mkdirs path ... does not contain calling
            // package" SecurityException。
            if (!ApkLoader.wrapExternalDirs(svc, host, loaded.loadedApk)) {
                Log.w(TAG, "service external dirs wrap failed");
            }
        }
    }

    /** 反射取 IActivityManager（隐藏成员，SDK 桩里不可见）。 */
    private static Object activityManagerService() {
        try {
            Method m = Class.forName("android.app.ActivityManager")
                    .getDeclaredMethod("getService");
            m.setAccessible(true);
            return m.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }
}
