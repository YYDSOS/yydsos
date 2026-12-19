package com.minimundo.next.core;

import android.content.Context;

import com.minimundo.next.clone.CloneConfig;
import com.minimundo.next.clone.Reflect;

/**
 * binder 参数通用改写：目标包名 → 宿主包名，覆盖"顶层字符串"与"按类型定位的嵌套字段"
 * 两类形态，外加 AttributionSource 链修正。
 *
 * <p>本类维护一张"类型 → 调用方包名字段"表（Mundo {@code s41} 的字段定位
 * 等价物）：先按类型在参数数组里定位对象，再把它的调用方包名字段写成宿主。
 * 归属类校验（AppOps、Location 的 GeocoderParams、IME 的 EditorInfo、
 * WMS TOAST 的 LayoutParams 等）都按"参数里上报的包名 + uid"比对，uid 是
 * 宿主的，包名也必须换成宿主的。直接改参数串无法触及对象内部字段，因此按
 * 类型定位后写字段。</p>
 *
 * <p>未启用克隆模式时退化为纯 AttributionSource 修正。</p>
 */
public final class PackageArgs {

    /** "类型 → 调用方包名字段"表（Mundo {@code s41} 字段定位的等价物）。 */
    private static final String[][] FIELD_SPECS = {
            {"android.view.WindowManager.LayoutParams", "packageName"},
            {"android.view.inputmethod.EditorInfo", "packageName"},
            {"android.location.GeocoderParams", "mPackageName"},
            {"android.location.provider.ReverseGeocodeRequest", "mCallingPackage"},
            {"android.location.provider.ForwardGeocodeRequest", "mCallingPackage"},
    };

    /** 延迟解析的 (Class, fieldName) 对：首次用到才 Class.forName，ROM 缺类即跳过。 */
    private static volatile Object[][] sTargets;

    private PackageArgs() {
    }

    /** 就地改写一组 binder 调用参数；未启用克隆模式时为纯 AttributionSource 修正。 */
    public static void rewrite(Object[] args) {
        if (args == null) {
            return;
        }
        String target = null;
        String hostPkg = null;
        if (CloneConfig.enabled()) {
            target = CloneConfig.target();
            Context host = Engine.context();
            hostPkg = host != null ? host.getPackageName() : null;
        }
        // 表只在启用克隆、且拿到宿主包名后才解析——非克隆进程零额外开销。
        Object[][] targets = (target != null && hostPkg != null) ? fieldTargets() : null;
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            if (a instanceof String) {
                if (target != null && hostPkg != null && target.equals(a)) {
                    args[i] = hostPkg;
                }
            } else if (a instanceof android.content.ComponentName) {
                // ComponentName 定向改写——只改目标包名自己的组件（autofill
                // startSession 的 componentName、appwidget 的 provider 组件等：
                // 服务端按 cn.getPackageName 校验归属，插件包名直接
                // SecurityException）。包名换宿主、类名保留——服务端查宿主无此
                // 组件时按"未注册"降级应答，语义等价且不炸。
                // 必须限定目标包名：参数里出现的第三方组件（GMS、推送 SDK
                // 固定组件等）归属本就与 uid 无关，改宿主会让服务端按宿主查
                // 组件失败，调用全部落空。
                android.content.ComponentName cn = (android.content.ComponentName) a;
                if (hostPkg != null && target != null
                        && target.equals(cn.getPackageName())
                        && !hostPkg.equals(cn.getPackageName())) {
                    args[i] = new android.content.ComponentName(hostPkg, cn.getClassName());
                }
            } else if (a != null) {
                // 按类型定位：命中已知"调用方包名字段"类型 → 改写其字段（Mundo s41）。
                if (targets != null && rewriteField(a, targets, hostPkg)) {
                    continue;
                }
                AttributionSources.fix(a);
            }
        }
    }

    /** 参数是已知类型时写其调用方包名字段；命中返回 true。 */
    private static boolean rewriteField(Object arg, Object[][] targets, String hostPkg) {
        for (Object[] t : targets) {
            if (((Class<?>) t[0]).isInstance(arg)) {
                return Reflect.set(arg, (String) t[1], hostPkg);
            }
        }
        return false;
    }

    private static Object[][] fieldTargets() {
        Object[][] t = sTargets;
        if (t == null) {
            java.util.ArrayList<Object[]> list = new java.util.ArrayList<>(FIELD_SPECS.length);
            for (String[] spec : FIELD_SPECS) {
                try {
                    list.add(new Object[]{Class.forName(spec[0]), spec[1]});
                } catch (Throwable ignored) {
                    // ROM 无此类：跳过（Mundo 失败静默哲学）。
                }
            }
            t = list.toArray(new Object[0][]);
            sTargets = t;
        }
        return t;
    }
}
