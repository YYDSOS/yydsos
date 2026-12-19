package com.minimundo.next.core;

import android.os.IBinder;
import android.os.Process;
import android.util.Log;

import com.minimundo.next.clone.CloneConfig;
import com.minimundo.next.clone.Reflect;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * IContentProvider 桥：把每次 binder 调用参数里的 AttributionSource 改写成宿主身份。
 *
 * <p>崩溃样本 {@code com.aichat.app}：加固包的 MainActivity 里 WebView 初始化读
 * {@code Settings.System.getInt} → {@code Settings$NameValueCache.getStringForUser}
 * → {@code ContentProviderProxy.call}，把"调用方归属来源"连同 binder 请求发出去。
 * 该归属来源带目标包名，而对端 {@code AppOpsManager.checkPackage(uid, packageName)}
 * 看到 (目标包名, 宿主 uid) 不匹配，直接抛
 * {@code SecurityException: Package com.aichat.app does not belong to 10239}。</p>
 *
 * <p>MiniMundo 里目标 App 的 ContextImpl 是目标自己建的那一个（加固包尤甚），
 * 逐个改写 Context 字段既脆弱又容易漏；这里对齐 Solo 的
 * {@code ContentProviderHolderBridge}/{@code ContentProviderBridge}：在系统返回
 * 的 Holder 上把真实 IContentProvider 包一层，后续每次调用都改写 args[0] 的
 * AttributionSource 链——与上下文是谁无关，命中所有系统 Provider 读取。</p>
 */
public final class ContentProviderBridge implements InvocationHandler {

    private static final String TAG = "MiniMundo";

    private final Object mBase;

    private ContentProviderBridge(Object base) {
        mBase = base;
    }

    /** 包装 ContentProviderHolder 的 provider 字段；任何异常原样返回。 */
    public static Object wrapHolder(Object holder) {
        if (holder == null || !CloneConfig.enabled()) {
            return holder;
        }
        try {
            Object provider = Reflect.get(holder, "provider");
            if (provider == null) {
                return holder;
            }
            Object wrapped = wrap(provider);
            if (wrapped != provider) {
                Reflect.set(holder, "provider", wrapped);
                Log.i(TAG, "provider bridged for attribution rewrite");
            }
        } catch (Throwable t) {
            Log.w(TAG, "wrap holder failed: " + t.getMessage());
        }
        return holder;
    }

    /** 包装原始 IContentProvider，失败或已包装时原样返回。 */
    public static Object wrap(Object provider) {
        if (provider == null || Proxy.isProxyClass(provider.getClass())) {
            return provider;
        }
        try {
            Class<?> iContentProvider = Class.forName("android.content.IContentProvider");
            if (!iContentProvider.isInstance(provider)) {
                return provider;
            }
            return Proxy.newProxyInstance(iContentProvider.getClassLoader(),
                    new Class<?>[]{iContentProvider, IBinder.class},
                    new ContentProviderBridge(provider));
        } catch (Throwable t) {
            Log.w(TAG, "wrap IContentProvider failed: " + t.getMessage());
            return provider;
        }
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        PackageArgs.rewrite(args);
        try {
            return method.invoke(mBase, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause() != null ? e.getCause() : e;
        }
    }
}
