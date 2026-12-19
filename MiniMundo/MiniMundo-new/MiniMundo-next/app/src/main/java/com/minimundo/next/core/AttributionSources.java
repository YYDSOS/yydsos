package com.minimundo.next.core;

import android.os.Process;

import com.minimundo.next.clone.Reflect;

/**
 * AttributionSource 链式改写（公共工具）。
 *
 * <p>A12+ 随 binder 发出的"调用方包名"藏在 {@code AttributionSource} 里，
 * 对端（AppOps/WMS/AMS）用 {@code checkPackage(uid, packageName)} 校验归属。
 * 目标 app 的 Context 里这串是目标包名，uid 却是宿主——出网关前必须统一
 * 改成宿主身份（ContextIdentity.fixToHost 的 binder 出口版）。</p>
 *
 * <p>本类挂在三条热路径上：IWindowSession（每帧 relayout/触摸/焦点）、
 * IContentProvider（Settings 等系统读）、AmHook 的 provider 拿取。每帧渲染
 * 都会进 {@link #fix}，所以类加载、宿主身份、成员查找全部静态缓存或
 * 快判跳过，稳态开销 = 每参数一次 instanceof。</p>
 */
public final class AttributionSources {

    /** android.content.AttributionSource（API 31+，低版本设备为 null 直接跳过）。 */
    private static final Class<?> ATTR_CLASS = resolveAttrClass();

    private static final int HOST_UID = Process.myUid();

    /** 宿主包名缓存（Engine.context 就绪后填充）。 */
    private static volatile String sHostPkg;

    private AttributionSources() {
    }

    private static Class<?> resolveAttrClass() {
        try {
            return Class.forName("android.content.AttributionSource");
        } catch (Throwable t) {
            return null;
        }
    }

    private static String hostPkg() {
        String v = sHostPkg;
        if (v == null) {
            android.content.Context host = Engine.context();
            v = host != null ? host.getPackageName() : null;
            if (v != null) {
                sHostPkg = v;
            }
        }
        return v;
    }

    /**
     * 就地改写参数里的 AttributionSource 链（每一跳 packageName/uid → 宿主）。
     * 非 AttributionSource 参数静默跳过，异常吞掉（身份改写失败不能影响调用）。
     */
    public static void fix(Object arg) {
        if (arg == null || ATTR_CLASS == null || !ATTR_CLASS.isInstance(arg)) {
            return;
        }
        String hostPkg = hostPkg();
        if (hostPkg == null) {
            return;
        }
        try {
            Object node = arg;
            for (int i = 0; node != null && i < 16; i++) {
                Object state = Reflect.get(node, "mAttributionSourceState");
                if (state != null) {
                    // 已是宿主身份的节点跳过写入（每帧带进来的多是同一个实例，
                    // 已改写过；这里只读一次字段做快判，省掉两次反射写）。
                    if (!hostPkg.equals(Reflect.get(state, "packageName"))) {
                        Reflect.set(state, "packageName", hostPkg);
                        Reflect.set(state, "uid", HOST_UID);
                    }
                } else {
                    Reflect.set(node, "mPackageName", hostPkg);
                }
                Object next = Reflect.invokeNoArg(node, "getNext");
                if (next == null || next == node) {
                    break;
                }
                node = next;
            }
        } catch (Throwable ignored) {
        }
    }
}
