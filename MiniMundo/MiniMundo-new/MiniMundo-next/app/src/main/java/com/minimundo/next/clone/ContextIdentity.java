package com.minimundo.next.clone;

import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Process;
import android.util.Log;

/**
 * 身份修正：让目标 app 的 Context 对系统服务自称宿主包名。
 *
 * <p>关键矛盾——目标是"以宿主身份"运行的（同一个 uid、同一个进程），但框架到处会用
 * Context 的包名去校验/路由：ContentResolver 走 MIME/权限、AppOps 记调用方、
 * AttributionSource 归属、Notification 归属……如果这些字段报的是目标包名，而 uid 却是
 * 宿主的，对端 {@code AppOpsManager.checkPackage(uid, packageName)} 直接抛
 * {@code SecurityException: Package <目标> does not belong to <宿主uid>}。</p>
 *
 * <p>最阴的一点在 Android 12+：随 binder 请求发出去的"调用方包名"不在 ContextImpl
 * 上，而是藏在 {@code ContextImpl.mAttributionSource.mAttributionSourceState} 里。
 * 只改 ContextImpl.mPackageName 不够，例如
 * {@code Settings.Global.getString} 这一跳就会暴露该字段。这里同时修补
 * AttributionSource 链，数据目录/资源保持目标不动。</p>
 */
public final class ContextIdentity {

    private static final String TAG = "MiniMundo";

    private static final java.util.concurrent.atomic.AtomicBoolean sIdentityLogged =
            new java.util.concurrent.atomic.AtomicBoolean();

    private ContextIdentity() {
    }

    public static void fixToHost(Context context, String hostPkg) {
        Object impl = unwrap(context);
        if (impl == null) {
            return;
        }
        // 身份字段分两层：
        //   - sys-facing：mBasePackageName / mOpPackageName / AttributionSource 全
        //     改宿主（AppOps/归属校验按"包名+uid"比对，uid 是宿主的）；
        //   - mPackageName 保留目标包名：getPackageName 决定 app 内组件拼接、
        //     FileProvider authority、Hilt key 等大量逻辑，改宿主会全面回归。
        Reflect.set(impl, "mBasePackageName", hostPkg);
        Reflect.set(impl, "mOpPackageName", hostPkg);
        fixAttributionSource(impl, hostPkg);
        ContentResolver resolver = (ContentResolver) Reflect.get(impl, "mContentResolver");
        if (resolver != null) {
            Reflect.set(resolver, "mPackageName", hostPkg);
        }
        // 外部存储沙箱统一由 CloneContext 方法覆盖
        // （Application/Activity/Service 三链 wrapExternalDirs）+ IoRedirect
        // 的 Libcore.Os 代理兜底，不走 ContextImpl 字段预热（现代版本没有
        // 对应字段缓存，set 会静默失败）。
        // 每个 Activity/Service 的 ContextImpl 都要走一遍，日志只留进程首次。
        if (sIdentityLogged.compareAndSet(false, true)) {
            Log.i(TAG, "context identity (sys-facing) rewritten to " + hostPkg);
        }
    }

    /** 剥掉 ContextThemeWrapper/ContextWrapper，拿到真正的 ContextImpl。 */
    public static Object unwrap(Context context) {
        Context target = context;
        int deep = 0;
        while (target instanceof ContextWrapper) {
            Object base = Reflect.get(target, "mBase");
            if (!(base instanceof Context) || base == target) {
                break;
            }
            target = (Context) base;
            if (++deep >= 10) {
                break;
            }
        }
        return "android.app.ContextImpl".equals(target.getClass().getName()) ? target : null;
    }

    /**
     * 修补 AttributionSource 链。A12+ 的真实字段是 {@code mAttributionSourceState}
     * （packageName + uid），且可能是一串 next 链接；uid 必须与包名一致，否则对端
     * checkPackage 依旧不过。
     */
    private static void fixAttributionSource(Object impl, String hostPkg) {
        try {
            int hostUid = Process.myUid();
            Object attr = Reflect.get(impl, "mAttributionSource");
            while (attr != null) {
                Object state = Reflect.get(attr, "mAttributionSourceState");
                if (state != null) {
                    Reflect.set(state, "packageName", hostPkg);
                    Reflect.set(state, "uid", hostUid);
                }
                attr = Reflect.invokeNoArg(attr, "getNext");
            }
        } catch (Throwable ignored) {
        }
    }
}
