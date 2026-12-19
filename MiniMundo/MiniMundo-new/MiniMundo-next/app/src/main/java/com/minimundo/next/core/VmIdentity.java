package com.minimundo.next.core;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.StrictMode;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.Arrays;

/**
 * 进程级身份与行为豁免。
 *
 * <p>装载前在 VMRuntime 层把进程身份切换为目标，并关闭会破坏虚拟化/
 * 加固包解密自检的平台行为变更。framework 层的包名改写（VIdentity/
 * IoRedirect）对壳 native 代码无效，壳 JNI 读取的是 VMRuntime 状态。
 *
 * <p>动作清单：
 * <ul>
 *   <li>VMRuntime.setProcessPackageName(目标包名)（SDK28+）</li>
 *   <li>VMRuntime.setProcessDataDirectory(沙箱目录)（SDK29+）</li>
 *   <li>VMRuntime.setTargetSdkVersion(目标 targetSdk)</li>
 *   <li>DdmHandleAppName.setAppName（SDK30+ 两参，否则三参）</li>
 *   <li>StrictMode.disableDeathOnFileUriExposure</li>
 *   <li>Security.removeProvider("AndroidNSSP")（SDK28+）</li>
 *   <li>RecordingCanvas.MAX_BITMAP_SIZE = MAX_VALUE（SDK29+）</li>
 *   <li>disabledCompatChanges 追加 14 项 + AppCompatCallbacks.install（SDK30+）</li>
 *   <li>graphics.Compatibility.setTargetSdkVersion(3)（SDK31+）</li>
 *   <li>ZipPathValidator.clearCallback（SDK34+）</li>
 *   <li>清理 TelephonyManager 系静态缓存，使既有单例重新 getService 后
 *       命中新代理</li>
 * </ul>
 *
 * <p>时序：必须在 ServiceCacheHook/ServiceManagerHook 之后调用，清理缓存后
 * 重新获取才能命中代理。目标 targetSdk 低于宿主时，平台行为会回退到宿主
 * 进程的假设（notification/前台服务等）。</p>
 */
public final class VmIdentity {
    private static final String TAG = "MiniMundo";

    /** 追加的 14 个 compat change ID（排序后安装）。 */
    private static final long[] EXTRA_COMPAT_CHANGES = {
            218865702L, 154726397L, 241104082L, 255371817L, 160794467L,
            148963590L, 171317480L, 144027538L, 148964793L, 169887240L,
            147798919L, 309578419L, 270674727L, 463348571L,
    };

    private VmIdentity() {
    }

    public static void apply(Context host, String target, String sandboxDataDir) {
        applyVmRuntime(host, target, sandboxDataDir);
        applyDdmAppName(target, host);
        applyG41Exemptions(host);
        clearTelephonyStatics();
        Log.i(TAG, "vm identity applied: " + target);
    }

    /** iz0：VMRuntime 三件套。hidden API，依赖 EngineApp 的全量豁免。 */
    private static void applyVmRuntime(Context host, String target, String sandboxDataDir) {
        Class<?> vm;
        Object rt;
        try {
            vm = Class.forName("dalvik.system.VMRuntime");
            rt = vm.getMethod("getRuntime").invoke(null);
        } catch (Throwable t) {
            Log.w(TAG, "vmruntime unavailable", t);
            return;
        }
        // 三项互相独立：API 21-27 缺少 setProcessPackageName（SDK28 才
        // 加入），若共用 try 会连带跳过仍可用的 setTargetSdkVersion。
        boolean pkgOk = safeInvoke(vm, rt, "setProcessPackageName", target);
        boolean dirOk = safeInvoke(vm, rt, "setProcessDataDirectory", sandboxDataDir);
        int targetSdk = -1;
        try {
            ApplicationInfo ai = host.getPackageManager().getApplicationInfo(target, 0);
            targetSdk = ai.targetSdkVersion;
            safeInvoke(vm, rt, "setTargetSdkVersion", targetSdk);
        } catch (Throwable t) {
            Log.w(TAG, "target sdk lookup failed", t);
        }
        Log.i(TAG, "vmruntime identity: pkg=" + target + "(" + pkgOk + ")"
                + " data=" + sandboxDataDir + "(" + dirOk + ")"
                + " targetSdk=" + targetSdk);
    }

    /** 单项 VMRuntime 调用：方法不存在/调用失败仅记 verbose，不影响其余项。 */
    private static boolean safeInvoke(Class<?> cls, Object self, String name, Object arg) {
        try {
            invokeIfPresent(cls, self, name, arg);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        } catch (Throwable t) {
            Log.w(TAG, name + " failed", t);
            return false;
        }
    }

    /** xx0.d 的 DdmHandleAppName：SDK30+ 两参 (name, userId)，否则三参 (name, pkg, userId)。 */
    private static void applyDdmAppName(String target, Context host) {
        try {
            Class<?> c = Class.forName("android.ddm.DdmHandleAppName");
            int uid = android.os.Process.myUid();
            int userId = uid / 100000;
            Method m2;
            try {
                m2 = c.getMethod("setAppName", String.class, int.class);
            } catch (NoSuchMethodException e) {
                m2 = null;
            }
            if (m2 != null) {
                m2.invoke(null, target, userId);
            } else {
                c.getMethod("setAppName", String.class, String.class, int.class)
                        .invoke(null, target, host.getPackageName(), userId);
            }
        } catch (Throwable t) {
            Log.w(TAG, "ddm app name failed", t);
        }
    }

    /** g41.b/a：StrictMode/NSSP/位图上限/compat changes/图形兼容/zip 校验。 */
    private static void applyG41Exemptions(Context host) {
        int sdk = Build.VERSION.SDK_INT;
        try {
            StrictMode.class.getMethod("disableDeathOnFileUriExposure").invoke(null);
        } catch (Throwable ignored) {
        }
        if (sdk >= 28) {
            try {
                java.security.Security.removeProvider("AndroidNSSP");
            } catch (Throwable ignored) {
            }
            try {
                Class<?> rc = Class.forName("android.graphics.RecordingCanvas");
                java.lang.reflect.Field f = rc.getDeclaredField("MAX_BITMAP_SIZE");
                f.setAccessible(true);
                f.setInt(null, Integer.MAX_VALUE);
            } catch (Throwable ignored) {
            }
        }
        if (sdk >= 31) {
            try {
                Class.forName("android.graphics.Compatibility")
                        .getMethod("setTargetSdkVersion", int.class).invoke(null, 3);
            } catch (Throwable ignored) {
            }
        }
        if (sdk >= 34) {
            try {
                Class.forName("dalvik.system.ZipPathValidator")
                        .getMethod("clearCallback").invoke(null);
            } catch (Throwable ignored) {
            }
        }
        if (sdk >= 30) {
            try {
                Object thread = com.minimundo.next.clone.ActivityThreadCompat.current();
                Object bound = com.minimundo.next.clone.Reflect.get(thread, "mBoundApplication");
                if (bound != null) {
                    long[] cur = (long[]) com.minimundo.next.clone.Reflect.get(bound,
                            "disabledCompatChanges");
                    long[] all = new long[(cur != null ? cur.length : 0)
                            + EXTRA_COMPAT_CHANGES.length];
                    if (cur != null) {
                        System.arraycopy(cur, 0, all, 0, cur.length);
                    }
                    System.arraycopy(EXTRA_COMPAT_CHANGES, 0, all,
                            cur != null ? cur.length : 0, EXTRA_COMPAT_CHANGES.length);
                    Arrays.sort(all);
                    com.minimundo.next.clone.Reflect.set(bound, "disabledCompatChanges", all);
                    Class<?> acc = Class.forName("android.app.AppCompatCallbacks");
                    try {
                        acc.getMethod("install", long[].class, long[].class)
                                .invoke(null, all, new long[0]);
                    } catch (NoSuchMethodException e) {
                        acc.getMethod("install", long[].class).invoke(null, (Object) all);
                    }
                    Log.i(TAG, "compat changes installed: " + all.length);
                }
            } catch (Throwable t) {
                Log.w(TAG, "compat changes install failed", t);
            }
        }
    }

    /** l01 组合拳：sCache 劫持后清框架静态单例，逼既有调用方重取新代理。 */
    private static void clearTelephonyStatics() {
        int sdk = Build.VERSION.SDK_INT;
        if (sdk >= 31) {
            nullStatic("android.telephony.TelephonyManager", "sITelephony");
        }
        if (sdk >= 30) {
            nullStatic("android.telephony.TelephonyManager", "sIPhoneSubInfo");
            nullStatic("android.telephony.TelephonyRegistryManager", "sRegistry");
        }
    }

    private static void nullStatic(String cls, String field) {
        try {
            java.lang.reflect.Field f = Class.forName(cls).getDeclaredField(field);
            f.setAccessible(true);
            f.set(null, null);
        } catch (Throwable ignored) {
        }
    }

    private static void invokeIfPresent(Class<?> cls, Object self, String name, Object arg)
            throws Exception {
        // 形参可能是 primitive（int.class），装箱实参的 getClass 是包装类，
        // 逐级 superclass 找不到——先做包装类→primitive 映射再查。
        Class<?> ptype = arg.getClass();
        if (ptype == Integer.class) {
            ptype = int.class;
        } else if (ptype == Long.class) {
            ptype = long.class;
        } else if (ptype == Boolean.class) {
            ptype = boolean.class;
        } else if (ptype == Float.class) {
            ptype = float.class;
        } else if (ptype == Double.class) {
            ptype = double.class;
        }
        for (Class<?> t = cls; t != null; t = t.getSuperclass()) {
            try {
                Method m = t.getDeclaredMethod(name, ptype);
                m.setAccessible(true);
                m.invoke(self, arg);
                return;
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException(cls.getName() + "." + name);
    }
}
