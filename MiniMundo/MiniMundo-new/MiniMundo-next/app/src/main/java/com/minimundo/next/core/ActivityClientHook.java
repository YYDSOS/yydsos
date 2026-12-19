package com.minimundo.next.core;

import android.util.Log;

import com.minimundo.next.clone.Reflect;

/**
 * A14+ ActivityClient controller 缓存对齐（Mundo c21/w01 等价物）。
 *
 * <p>A14 起 ActivityThread 的生命周期上报与 finish 走
 * {@code ActivityClient.getInstance()}：静态 {@code sInstance}
 * （Singleton&lt;ActivityClient&gt;）构造时从 {@code INTERFACE_SINGLETON}
 * 取 {@code IActivityClientController}；该 create() 链是
 * {@code ActivityTaskManager.getService().getActivityClientController()}，
 * 中途压着两层静态 Singleton 缓存（{@code IActivityTaskManagerSingleton}
 * 的 {@code mInstance}、controller singleton 的 {@code mKnownInstance}）。
 * 任一层在 hook 安装前已被实例化，controller 就持有未桥接的裸 ATMS
 * binder：生命周期上报、finishActivity 全部绕开 activity_task 代理——
 * finish trace / 改写缺口，getCallingPackage 类查询也拿宿主值。</p>
 *
 * <p>对齐：ServiceCacheHook 换绑 sCache 之后清空这三处缓存，让后续
 * {@code ActivityClient.getInstance()} 按原链重建——重建路径必经
 * ServiceManager → sCache 桥接 binder → 我们的 activity_task Handler。
 * 字段全是 framework 内部实现，旧版本无 ActivityClient 时静默跳过；
 * 同进程二次装载重复清零等价幂等。</p>
 */
public final class ActivityClientHook {

    private static final String TAG = "MiniMundo";

    private ActivityClientHook() {
    }

    public static void install() {
        int cleared = 0;
        cleared += clearSingleton("android.app.ActivityTaskManager",
                "IActivityTaskManagerSingleton");
        cleared += clearSingleton("android.app.ActivityClient", "sInstance");
        cleared += clearControllerSingleton();
        Log.i(TAG, "activity client caches cleared: " + cleared);
    }

    /** 清 Singleton 基类缓存字段 mInstance；类/字段缺失返回 0。 */
    private static int clearSingleton(String className, String fieldName) {
        try {
            Object singleton = Reflect.get(Class.forName(className), fieldName);
            if (singleton == null) {
                return 0;
            }
            return Reflect.set(singleton, "mInstance", null) ? 1 : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** ActivityClient.INTERFACE_SINGLETON：mKnownInstance 与基类 mInstance 都清。 */
    private static int clearControllerSingleton() {
        try {
            Object singleton = Reflect.get(Class.forName("android.app.ActivityClient"),
                    "INTERFACE_SINGLETON");
            if (singleton == null) {
                return 0;
            }
            int n = 0;
            if (Reflect.set(singleton, "mKnownInstance", null)) {
                n++;
            }
            if (Reflect.set(singleton, "mInstance", null)) {
                n++;
            }
            return n;
        } catch (Throwable t) {
            return 0;
        }
    }
}
