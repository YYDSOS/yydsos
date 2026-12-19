package com.minimundo.next.clone;

import android.app.Application;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 把目标 app "认领"为进程自身（对齐 Mundo p30.m2099c）。
 *
 * <p>Mundo 的 MundoAppThread 在装载目标后做了三件事，让进程彻底"化身"目标：
 * <pre>
 *   loadedApk = target.createPackageContext(targetPkg, 3)
 *   boundApplication.appInfo = loadedApk.getApplicationInfo
 *   boundApplication.info    = loadedApk
 *   activityThread.mInitialApplication = makeApplication(false, null)
 * </pre>
 *
 * <p>只创建目标 Application 而不挂到 ActivityThread 上时，目标里的
 * {@code (App) getApplication} 会拿到宿主的 MMApp → ClassCastException。
 * 把 mInitialApplication 与 mBoundApplication 一起换成目标，新起的 Context
 * 才会以目标包名构造（getPackageName 返回目标，供 App 自身拼组件用），而
 * 系统身份由 {@link ContextIdentity} 单独负责。</p>
 */
public final class ApplicationBridge {

    private static final String TAG = "MiniMundo";

    private ApplicationBridge() {
    }

    public static void adopt(ApkLoader.Loaded loaded) {
        Application app = loaded.application;
        if (app == null) {
            return;
        }
        try {
            Object thread = ActivityThreadCompat.current();

            // 1) 进程级 Application 指针 → 目标 Application（getApplication 返回正确类型）。
            Reflect.set(thread, "mInitialApplication", app);

            // 2) AppBindData.appInfo / .info → 目标，使后续新建 Context 以目标包构建。
            Object appInfo = invokeNoArg(loaded.loadedApk, "getApplicationInfo");
            Object bound = Reflect.get(thread, "mBoundApplication");
            if (bound != null) {
                Reflect.set(bound, "appInfo", appInfo);
                Reflect.set(bound, "info", loaded.loadedApk);
            }

            // 3) appInfo 数据目录 → 克隆沙箱（Mundo dv0.m664b 同义）。
            if (appInfo != null) {
                Reflect.set(appInfo, "dataDir", loaded.sandbox.dataDir().getAbsolutePath());
                Reflect.set(appInfo, "deviceProtectedDataDir",
                        loaded.sandbox.dataDir().getAbsolutePath());
            }

            Log.i(TAG, "adopted target Application: " + app.getClass().getName());
        } catch (Throwable t) {
            Log.w(TAG, "adopt Application failed", t);
        }
    }

    private static Object invokeNoArg(Object target, String name) {
        try {
            Method m = Reflect.findMethod(target.getClass(), name);
            return m != null ? m.invoke(target) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
