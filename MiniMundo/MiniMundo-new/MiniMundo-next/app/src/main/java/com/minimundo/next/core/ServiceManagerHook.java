package com.minimundo.next.core;

import android.os.IBinder;
import android.util.Log;

import com.minimundo.next.clone.Reflect;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * ServiceManager.sServiceManager 兜底代理（Mundo {@code w41.e} 复刻，经 {@link ProxyEngine} 装配）。
 *
 * <p>{@link ServiceCacheHook} 只换绑 sCache 的既有条目——SDK 34 新增的
 * {@code getServiceWithMetadata}/{@code getDeclaredService}/{@code waitForService}
 * 家族与任何缓存未命中的获取路径都直取 {@code rawGetService}，绕过换绑。Mundo 在
 * sCache 之外还劫持 {@code ServiceManager.sServiceManager} 字段，覆盖这些旁路。本类
 * 把该单例整体换成代理：名单内服务的获取请求一律应答 sCache 中的换绑 binder，
 * 其余调用经安装期缓存的原始单例透传。</p>
 *
 * <p>{@code getServiceWithMetadata}（返回类型 {@code android.os.Service}）
 * 不能直接返回 IBinder，否则调用方按 {@code Service} 接收即
 * ClassCastException。本实现按 method 返回类型自适应：IBinder 返回原样、
 * {@code Service} 类型经 {@code Service.binder(IBinder)} 构造，其余
 * （listServices 等）透传。</p>
 *
 * <p>递归防护：代理内部一律走安装期缓存的原始 IServiceManager 引用，不再触碰
 * {@code ServiceManager} 对外入口。</p>
 */
public final class ServiceManagerHook {

    private static final String TAG = "MiniMundo";

    /** 有缓存语义的获取型方法（命中即回换绑 binder）。 */
    private static final java.util.HashSet<String> FETCH = new java.util.HashSet<>(java.util.Arrays.asList(
            "getService", "checkService", "waitForService", "getDeclaredService",
            "waitForDeclaredService", "getServiceWithMetadata"));

    private static volatile Object sRawManager;
    private static volatile java.util.Map<String, IBinder> sCacheRef;

    private ServiceManagerHook() {
    }

    @SuppressWarnings("unchecked")
    public static void install() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            // 触发单例初始化（早期进程 sServiceManager 可能为 null）
            sm.getMethod("getService", String.class).invoke(null, "activity");
            Field f = sm.getDeclaredField("sServiceManager");
            f.setAccessible(true);
            Object raw = f.get(null);
            if (raw == null) {
                Log.w(TAG, "sServiceManager null, hook skipped");
                return;
            }
            Class<?> managerIface = pickManagerInterface(raw);
            if (managerIface == null) {
                Log.w(TAG, "sServiceManager no iface, hook skipped");
                return;
            }
            Field cacheField = sm.getDeclaredField("sCache");
            cacheField.setAccessible(true);
            Object cache = cacheField.get(null);
            if (cache instanceof java.util.Map) {
                sCacheRef = (java.util.Map<String, IBinder>) cache;
            }
            sRawManager = raw;
            Object proxy = ProxyEngine.wrap(managerIface, raw, FETCH_INTERCEPTOR);
            f.set(null, proxy);
            Log.i(TAG, "sServiceManager proxied via " + managerIface.getName());
        } catch (Throwable t) {
            Log.w(TAG, "sServiceManager hook failed: " + t);
        }
    }

    /**
     * 选出 raw 实现的 {@code IServiceManager} 接口。直接取 {@code getInterfaces()[0]}
     * 在暴露多个接口的 ROM 上可能拿到无关接口，代理类型不匹配会在框架回写强转时
     * 抛 ClassCastException，因此按名字定位并在缺失时回落。
     */
    private static Class<?> pickManagerInterface(Object raw) {
        Class<?>[] ifaces = raw.getClass().getInterfaces();
        for (Class<?> itf : ifaces) {
            if (itf.getName().endsWith(".IServiceManager")) {
                return itf;
            }
        }
        try {
            Class<?> direct = Class.forName("android.os.IServiceManager");
            if (direct.isInstance(raw)) {
                return direct;
            }
        } catch (Throwable ignored) {
            // 该版本无此隐藏类时忽略，回落首个接口。
        }
        return ifaces.length == 0 ? null : ifaces[0];
    }

    private static final ProxyEngine.Interceptor FETCH_INTERCEPTOR = new ProxyEngine.Interceptor() {
        @Override
        public Object invoke(Object origin, Method method, Object[] args) throws Throwable {
            String m = method.getName();
            if (!FETCH.contains(m) || args == null || args.length == 0
                    || !(args[0] instanceof String)) {
                return ProxyEngine.PASS.invoke(origin, method, args);
            }
            String name = (String) args[0];
            if (!isManaged(name)) {
                return ProxyEngine.PASS.invoke(origin, method, args);
            }
            java.util.Map<String, IBinder> cache = sCacheRef;
            IBinder wrapped = cache != null ? cache.get(name) : null;
            if (wrapped == null) {
                // 名单内但 sCache 未命中（换绑失败）→ 原始透传，保底不劣化。
                return ProxyEngine.PASS.invoke(origin, method, args);
            }
            Object adapted = adaptReturnType(method, wrapped);
            // 无法安全适配返回类型时透传原始结果，避免返回错误类型。
            if (adapted == NOT_ADAPTED) {
                return ProxyEngine.PASS.invoke(origin, method, args);
            }
            return adapted;
        }
    };

    /** 适配失败哨兵：调用方据此回退原始透传。 */
    private static final Object NOT_ADAPTED = new Object();

    /**
     * 名单内服务：单一来源 = {@link ServiceCacheHook#SERVICES}（派生自换绑表，
     * 两层名单永不漂移）。含 telephony registry 的无点别名（部分 ROM 的
     * 真实服务名，sCache 换绑键也是它）。
     */
    private static boolean isManaged(String name) {
        if ("telephonyregistry".equals(name)) {
            return true;
        }
        for (String[] svc : ServiceCacheHook.SERVICES) {
            if (svc[0].equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按方法返回类型适配换绑 binder：
     * <ul>
     *   <li>{@code IBinder} → 原样返回（getService/checkService/waitForService/getDeclaredService）</li>
     *   <li>{@code android.os.Service} → 经 {@code Service.binder(IBinder)} 构造（SDK 34+ getServiceWithMetadata）</li>
     *   <li>无法安全构造 → {@link #NOT_ADAPTED}（调用方回退原始透传）</li>
     * </ul>
     */
    private static Object adaptReturnType(Method method, IBinder wrapped) {
        Class<?> rt = method.getReturnType();
        if (IBinder.class.isAssignableFrom(rt)) {
            return wrapped;
        }
        if ("android.os.Service".equals(rt.getName())) {
            try {
                Method binder = Reflect.findMethod(rt, "binder", IBinder.class);
                if (binder != null) {
                    return binder.invoke(null, wrapped);
                }
            } catch (Throwable t) {
                Log.w(TAG, "adapt Service failed: " + t.getMessage());
            }
        }
        // 未知返回类型：无法保证类型安全，交由调用方回退原始透传。
        return NOT_ADAPTED;
    }
}
