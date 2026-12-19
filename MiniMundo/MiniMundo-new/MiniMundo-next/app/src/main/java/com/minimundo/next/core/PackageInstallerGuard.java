package com.minimundo.next.core;

import android.util.Log;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * IPackageInstaller 代理：包名改宿主 + 归属校验 SecurityException 降级。
 *
 * <p>PackageInstallerService 的每个入口都按"包名属于调用 uid"校验，克隆
 * 目标（目标包名 + 宿主 uid）必然被拒：
 * {@code Package com.aurora.store does not belong to 18812}。Aurora Store
 * 在 {@code AuroraApp.onCreate} 里调 {@code getMySessions()}，异常直接让
 * Application 创建失败，随后 Hilt 报 "must be attached to an
 * @HiltAndroidApp Application" 崩溃循环。</p>
 *
 * <p>两件事：参数里的目标包名改宿主（服务端放行，返回宿主的会话表，
 * 克隆内为空是语义正确的——克隆无法真正安装 APK），仍有漏网的归属异常
 * 按返回类型给默认值（查询返回空切片/空表，写操作吞掉）。</p>
 */
public final class PackageInstallerGuard implements InvocationHandler {

    private static final String TAG = "MiniMundo";

    private final Object mOrigin;

    private PackageInstallerGuard(Object origin) {
        mOrigin = origin;
    }

    /** 包一层代理；接口类或代理构造失败时原样返回。 */
    public static Object wrap(Object installer) {
        try {
            Class<?> iface = null;
            for (Class<?> c : installer.getClass().getInterfaces()) {
                if ("android.content.pm.IPackageInstaller".equals(c.getName())) {
                    iface = c;
                    break;
                }
            }
            if (iface == null) {
                return installer;
            }
            return Proxy.newProxyInstance(iface.getClassLoader(),
                    new Class<?>[]{iface}, new PackageInstallerGuard(installer));
        } catch (Throwable t) {
            Log.w(TAG, "package installer wrap failed", t);
            return installer;
        }
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        PackageArgs.rewrite(args);
        try {
            return method.invoke(mOrigin, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof SecurityException) {
                // 读类调用给默认值（getMySessions → 空切片）：克隆内没有
                // 属于目标包的会话是事实，返回空表让业务继续。写类调用
                // （createSession/commit 等）原样抛出——克隆无法真正安装
                // APK，让目标走它自己的失败分支，比返回假 sessionId 安全。
                Object fallback = Blockade.fallback(method, cause);
                if (fallback != null) {
                    return fallback;
                }
            }
            throw cause;
        }
    }
}
