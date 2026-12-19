package com.minimundo.next.core;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * 统一 binder 代理引擎。
 *
 * <p>用一套"动态代理 + 拦截器分发"的引擎套在任意系统
 * 服务接口上，新增服务只需注册一个 {@link Interceptor}，无需改动引擎。</p>
 *
 * <p>构成：
 * <ul>
 *   <li>{@link Interceptor}：拦截器基类，默认透传</li>
 *   <li>{@link #wrap}：iface 动态代理落在 InvocationHandler</li>
 * </ul></p>
 *
 * <p>递归防护：所有 Interceptor 收到的 {@code origin} 都是安装期缓存的"真身"引用，
 * 引擎自身不触碰 {@code ServiceManager} 对外入口——调用方负责保证 origin 不会回指代理。</p>
 */
public final class ProxyEngine {

    private static final Object[] EMPTY = new Object[0];

    private ProxyEngine() {
    }

    /**
     * 拦截器：对应 Mundo {@code a51.a(obj, method, args)}。
     *
     * <p>{@code origin} 永远是"真身"调用目标（非代理本身），实现里可直接
     * {@code method.invoke(origin, args)} 透传或改写 {@code args} 后再调用。</p>
     */
    public interface Interceptor {
        Object invoke(Object origin, Method method, Object[] args) throws Throwable;
    }

    /** 默认透传拦截器（对应 Mundo {@code ov0.a}）。 */
    public static final Interceptor PASS = new Interceptor() {
        @Override
        public Object invoke(Object origin, Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(origin, args);
            } catch (InvocationTargetException e) {
                throw e.getCause() != null ? e.getCause() : e;
            }
        }
    };

    /**
     * 用 {@code iface} 动态代理 {@code origin}，调用交给 {@code it} 分发
     * （对应 Mundo {@code new sx0(origin, handler)}）。
     *
     * <p>与 Mundo 的 {@code my0} 不同：这里直接代理接口本身（而不是包一层 IBinder），
     * 适用于把 Manager 单例 / Singleton.mInstance 的接口值整体换掉（{@code sServiceManager}、
     * {@code ActivityThread.sPackageManager} 等）。sCache 的"假 IBinder"注入仍由
     * {@link ServiceCacheHook} 负责，两者互补。</p>
     */
    public static Object wrap(Class<?> iface, final Object origin, final Interceptor it) {
        return Proxy.newProxyInstance(
                iface.getClassLoader(),
                new Class<?>[]{iface},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        return it.invoke(origin, method, args != null ? args : EMPTY);
                    }
                });
    }
}
