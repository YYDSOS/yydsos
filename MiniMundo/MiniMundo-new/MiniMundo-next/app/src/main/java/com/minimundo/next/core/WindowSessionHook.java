package com.minimundo.next.core;

import android.content.Context;
import android.os.IBinder;
import android.util.Log;

import com.minimundo.next.clone.Reflect;

/**
 * WMS 窗口会话归属修复。
 *
 * <p>关键事实：TOAST 窗口校验
 * {@code doesAddToastWindowRequireToken(packageName, callingUid, attachedWindow)}
 * 无 AttributionSource 参数——packageName 就是 {@code attrs.packageName}
 * （LayoutParams 对象内部字段），按它查 uid 归属，不匹配即抛
 * "Package &lt;包&gt; not in UID"。Params 是对象内嵌字段，参数串改写够不到。</p>
 *
 * <p>修复：代理 IWindowManager（openSession 返回值包一层 IWindowSession 代理），
 * 并把 WindowManagerGlobal 的静态 session 缓存换绑成代理——IWindowSession 代理里
 * 对 LayoutParams 参数就地改写 packageName 为宿主（本进程 uid 即宿主 uid，改后
 * 归属校验自洽，token 路径与官方一致）。字段名必须是
 * {@code sWindowSession}（写成 mWindowSession 会静默失败，代理永不生效）。</p>
 */
public final class WindowSessionHook {

    private static final String TAG = "MiniMundo";

    public static void install() {
        try {
            Class<?> global = Class.forName("android.view.WindowManagerGlobal");
            Class<?> wmIface = Class.forName("android.view.IWindowManager");
            Object wm = Reflect.get(global, "sWindowManagerService");
            if (wm == null) {
                IBinder b = (IBinder) Class.forName("android.os.ServiceManager")
                        .getMethod("getService", String.class).invoke(null, "window");
                wm = Class.forName("android.view.IWindowManager$Stub")
                        .getMethod("asInterface", IBinder.class).invoke(null, b);
            }
            if (wm == null) {
                Log.w(TAG, "window manager unavailable, hook skipped");
                return;
            }
            final Object base = wm;
            Object wmProxy = java.lang.reflect.Proxy.newProxyInstance(
                    wmIface.getClassLoader(),
                    new Class<?>[]{wmIface},
                    (p, method, args) -> {
                        if ("openSession".equals(method.getName())) {
                            PackageArgs.rewrite(args);
                            Object s = method.invoke(base, args);
                            return s != null ? wrapSession(s) : null;
                        }
                        PackageArgs.rewrite(args);
                        try {
                            return method.invoke(base, args);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause() != null ? e.getCause() : e;
                        }
                    });
            Reflect.set(global, "sWindowManagerService", wmProxy);
            // 已缓存的 session 直接换绑成代理（不依赖重开 openSession；
            // 字段名必须是 sWindowSession，写错会静默失败）。缓存为空时保持
            // null，等 getWindowSession 走 openSession 拦截路径。
            Object cur = Reflect.get(global, "sWindowSession");
            Reflect.set(global, "sWindowSession", cur != null ? wrapSession(cur) : null);
            Log.i(TAG, "IWindowSession hooked (params + LayoutParams rewrite), "
                    + (cur != null ? "cached session rebound" : "session pending openSession"));
            // 预热：立即经代理走一次 openSession，把 sWindowSession 固定为包裹
            // 版本。Reflect.set 对 Class 目标可能静默失败，首个窗口操作
            // 会拿到原始 session，Toast 归属校验依旧失败；预热让失效立即显形。
            if (cur == null) {
                try {
                    Object warmed = global.getMethod("getWindowSession").invoke(null);
                    Log.i(TAG, "window session eagerly wrapped: " + warmed);
                } catch (Throwable t) {
                    Log.w(TAG, "window session eager init failed", t);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "WindowSessionHook install failed", t);
        }
    }

    private static Object wrapSession(Object session) throws Exception {
        Class<?> iface = Class.forName("android.view.IWindowSession");
        final Object base = session;
        return java.lang.reflect.Proxy.newProxyInstance(
                iface.getClassLoader(),
                new Class<?>[]{iface},
                (p, method, args) -> {
                    PackageArgs.rewrite(args);
                    // 窗口添加专项兜底——ViewRootImpl 构造把
                    // context.getBasePackageName 写进 attrs.packageName；若
                    // 该 context 的 impl 身份没被修正（Application 链漏掉
                    // fixToHost），包名就是目标包，WMS 的
                    // doesAddToastWindowRequireToken 按"包名+uid"校验直接拒；
                    // 这里对 add* 方法显式扫 LayoutParams 改宿主并记录改写
                    // 结果，任何一层静默失败都在日志里显形。
                    if (method.getName().startsWith("add") && args != null) {
                        for (int i = 0; i < args.length; i++) {
                            if (args[i] instanceof android.view.WindowManager.LayoutParams) {
                                android.view.WindowManager.LayoutParams lp =
                                        (android.view.WindowManager.LayoutParams) args[i];
                                Context host = Engine.context();
                                if (host != null && !host.getPackageName()
                                        .equals(lp.packageName)) {
                                    String before = lp.packageName;
                                    lp.packageName = host.getPackageName();
                                    Log.i(TAG, "window session attrs.pkg " + before
                                            + " -> " + lp.packageName);
                                }
                            }
                        }
                    }
                    try {
                        return method.invoke(base, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause() != null ? e.getCause() : e;
                    }
                });
    }
}
