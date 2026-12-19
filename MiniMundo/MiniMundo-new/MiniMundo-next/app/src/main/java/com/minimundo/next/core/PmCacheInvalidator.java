package com.minimundo.next.core;

import android.util.Log;

import com.minimundo.next.clone.Reflect;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * PM / PermissionManager 缓存失效（Mundo {@code yw0} 复刻）。
 *
 * <p>这是"改写已安装、app 却仍拿到真身份"的高频根因：AOSP 的
 * {@code PackageManager} / {@code PermissionManager} 用
 * {@code PropertyInvalidatedCache} 缓存 {@code getPackageInfo}/{@code getApplicationInfo}/
 * {@code getPackagesForUid}/{@code checkPermission} 结果。服务端被代理改写后，客户端
 * 仍可能命中这些**系统级**缓存，拿到换绑前的旧值。</p>
 *
 * <p>Mundo 的做法（{@code yw0.b}）：拿各 PropertyInvalidatedCache 实例，逐个
 * {@code invalidate}。本类等价实现，且放在 {@link ServiceCacheHook}/{@code PmHook}
 * 安装**之后**执行——顺序反了会先被缓存的旧值覆盖。</p>
 *
 * <p>失败一律静默（字段不存在 = ROM 差异），与 Mundo 兜底哲学一致。</p>
 */
public final class PmCacheInvalidator {

    private static final String TAG = "MiniMundo";

    private PmCacheInvalidator() {
    }

    public static void install() {
        // PackageManager 常驻缓存
        clearStatic("android.content.pm.PackageManager", "sPackageInfoCache");
        clearStatic("android.content.pm.PackageManager", "sApplicationInfoCache");
        // PermissionManager 常驻缓存（SDK 30+）
        clearStatic("android.permission.PermissionManager", "sPackageNamePermissionCache");
        clearStatic("android.permission.PermissionManager", "sPermissionCache");
        clearStatic("android.permission.PermissionManager", "sPermissionRequestStateCache");
        // ApplicationPackageManager 的按 uid 包列表缓存（SDK 33+ 起有静态/实例两处）
        clearStatic("android.app.ApplicationPackageManager", "sGetPackagesForUidCache");
        clearInstance("android.app.ApplicationPackageManager", "mGetPackagesForUidCache");
        disableRomApiCache();
        proxyRomPackageManager();
        Log.i(TAG, "PM PropertyInvalidatedCache invalidated");
    }

    /**
     * 关掉 Honor / Huawei 的 PM 结果缓存（Joker {@code dg} 的做法）。
     *
     * <p>{@code HwApiCacheMangerEx} 是 ROM 在 PMS 客户端前面加的一层结果缓存，
     * 独立于 {@code PropertyInvalidatedCache}：我们清完标准缓存，它仍会把
     * 改写前的结果再吐回来（日志里的 {@code HwApiCacheMangerEx: need clear
     * apicache} 就是它在自愈）。Joker 的处理是直接把开关关掉而不是反复清：
     * {@code mPkg=null}（丢掉已缓存的包）、{@code bCanCache=false}、
     * {@code sUseCache / USE_CACHE=false}（关总开关）。缓存失效没有副作用，
     * 只是后续查询全部回源。</p>
     */
    private static void disableRomApiCache() {
        Object holder = null;
        for (String cls : new String[]{
                "hihonor.android.app.HwApiCacheMangerEx",
                "huawei.android.app.HwApiCacheMangerEx"}) {
            try {
                Class<?> c = Class.forName(cls);
                Method m = Reflect.findMethod(c, "getDefault");
                if (m != null) {
                    holder = m.invoke(null);
                }
                if (holder != null) {
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
        if (holder == null) {
            return;
        }
        int off = 0;
        if (Reflect.set(holder, "mPkg", null)) {
            off++;
        }
        if (Reflect.set(holder, "bCanCache", Boolean.FALSE)) {
            off++;
        }
        if (Reflect.set(holder, "sUseCache", Boolean.FALSE)) {
            off++;
        }
        if (Reflect.set(holder, "USE_CACHE", Boolean.FALSE)) {
            off++;
        }
        Log.i(TAG, "rom api cache disabled: " + off + " switches");
    }

    /**
     * Honor 的 PM 扩展单例（Pulse {@code p41}）。
     *
     * <p>{@code com.hihonor.android.content.pm.HwPackageManager} 把扩展服务实例存在
     * {@code PACKAGE_MANAGER_SINGLETON}（{@code android.util.Singleton}）里。目标 app
     * 查包/装包信息会先走这个单例，它直接回真实数据并绕过 {@code IPackageManager}
     * 的代理——在 Honor 机型上表现为"包名改了但查询结果还是宿主的"。做法：取当前
     * 实例 → 包一层动态代理（参数包名改写 + Blockade 兜底）→ 写回
     * {@code Singleton.mInstance}。</p>
     */
    private static void proxyRomPackageManager() {
        try {
            Class<?> hw = Class.forName("com.hihonor.android.content.pm.HwPackageManager");
            Field holder = Reflect.findField(hw, "PACKAGE_MANAGER_SINGLETON");
            if (holder == null) {
                return;
            }
            // 不引用 android.util.Singleton 类型：R8 的 lib 里没有这个隐藏类会
            // 直接报 Missing class。全部走反射（get()/mInstance）。
            Object singleton = holder.get(null);
            if (singleton == null) {
                return;
            }
            Object raw = Reflect.invokeNoArg(singleton, "get");
            if (raw == null) {
                return;
            }
            Class<?>[] ifaces = raw.getClass().getInterfaces();
            if (ifaces.length == 0) {
                return;
            }
            Object proxy = ProxyEngine.wrap(ifaces[0], raw, PACKAGE_REWRITE);
            Reflect.set(singleton, "mInstance", proxy);
            Log.i(TAG, "honor package manager singleton proxied: " + ifaces[0].getName());
        } catch (Throwable t) {
            // 非 Honor 机型 / 未暴露该单例：静默跳过。
            Log.v(TAG, "honor package manager singleton not proxied", t);
        }
    }

    /** 与 ServiceCacheHook 的 PackageRewriteHandler 同策略：改写参数，异常降级。 */
    private static final ProxyEngine.Interceptor PACKAGE_REWRITE = new ProxyEngine.Interceptor() {
        @Override
        public Object invoke(Object origin, Method method, Object[] args) throws Throwable {
            try {
                PackageArgs.rewrite(args);
                return method.invoke(origin, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                Object fallback = Blockade.fallback(method, cause);
                if (fallback != null) {
                    return fallback;
                }
                throw cause;
            }
        }
    };

    private static void clearStatic(String className, String fieldName) {
        try {
            Class<?> c = Class.forName(className);
            Field f = Reflect.findField(c, fieldName);
            if (f == null || !java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                return;
            }
            Object cache = f.get(null);
            invalidate(cache, className + "." + fieldName);
        } catch (Throwable ignored) {
        }
    }

    private static void clearInstance(String className, String fieldName) {
        try {
            android.content.Context host = Engine.context();
            if (host == null) {
                return;
            }
            Object apm = host.getPackageManager();
            if (apm == null) {
                return;
            }
            Field f = Reflect.findField(apm.getClass(), fieldName);
            if (f == null) {
                return;
            }
            Object cache = f.get(apm);
            invalidate(cache, className + "." + fieldName);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 让单个 {@code PropertyInvalidatedCache} 实例失效。
     *
     * <p>优先调 {@code clear()}（public final，整表丢弃）；没有则回退
     * {@code invalidateCache()}（按 cacheName 发失效消息）。此前按名字找的是
     * 不存在的 {@code invalidate()}，反射永远 miss，缓存其实一直没清——
     * 日志里一条 "cache invalidated" 都没有就是证据。</p>
     */
    private static void invalidate(Object cache, String label) {
        if (cache == null) {
            return;
        }
        try {
            Method m = Reflect.findMethod(cache.getClass(), "clear");
            if (m == null) {
                m = Reflect.findMethod(cache.getClass(), "invalidateCache");
            }
            if (m == null) {
                Log.v(TAG, "no invalidate method: " + label);
                return;
            }
            m.invoke(cache);
            Log.i(TAG, "cache invalidated: " + label);
        } catch (Throwable t) {
            Log.w(TAG, "cache invalidate failed: " + label + " (" + t.getMessage() + ")");
        }
    }
}
