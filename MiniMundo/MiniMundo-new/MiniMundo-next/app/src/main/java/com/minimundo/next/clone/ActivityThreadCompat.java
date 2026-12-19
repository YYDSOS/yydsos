package com.minimundo.next.clone;

import android.app.Application;
import android.os.Build;
import android.util.Log;

import java.io.FileInputStream;
import java.lang.reflect.Method;

/**
 * ActivityThread / 进程身份的统一兼容层。
 *
 * <p>克隆层多个入口（装载、Provider 安装、切换清理、失败页）都需要
 * {@code ActivityThread.currentActivityThread()} 与当前进程名。此前每个类各写
 * 一份 {@code Class.forName + getDeclaredMethod + setAccessible + invoke}：
 * 调用点分散、失败日志重复，而且每次都重新查找方法。这里集中一次查找并缓存，
 * 失败也缓存（ROM 缺字段时不再反复抛异常），调用方只关心结果。</p>
 *
 * <p>全部方法失败返回 null，绝不抛异常——这些路径位于进程启动早期，任何
 * 反射异常都不能阻断引擎自举。</p>
 */
public final class ActivityThreadCompat {

    private static final String TAG = "MiniMundo";

    private static volatile Method sCurrentThread;
    private static volatile boolean sCurrentThreadResolved;

    private static volatile Method sCurrentProcessName;
    private static volatile boolean sProcessNameResolved;

    private static volatile Method sCurrentPackageName;
    private static volatile boolean sPackageNameResolved;

    private ActivityThreadCompat() {
    }

    /** {@code ActivityThread.currentActivityThread()}；不可用时返回 null。 */
    public static Object current() {
        Method method = sCurrentThread;
        if (method == null) {
            if (sCurrentThreadResolved) {
                return null;
            }
            synchronized (ActivityThreadCompat.class) {
                if (!sCurrentThreadResolved) {
                    try {
                        method = Class.forName("android.app.ActivityThread")
                                .getDeclaredMethod("currentActivityThread");
                        method.setAccessible(true);
                        sCurrentThread = method;
                    } catch (Throwable t) {
                        Log.w(TAG, "ActivityThread.currentActivityThread unavailable", t);
                    } finally {
                        sCurrentThreadResolved = true;
                    }
                } else {
                    method = sCurrentThread;
                }
            }
        }
        if (method == null) {
            return null;
        }
        try {
            return method.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 当前进程名。API 28+ 走公开的 {@link Application#getProcessName()}；
     * 更低版本回退到隐藏的 {@code ActivityThread.currentProcessName()}。
     */
    public static String processName() {
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                String name = Application.getProcessName();
                if (name != null && !name.isEmpty()) {
                    return name;
                }
            } catch (Throwable ignored) {
            }
        }
        Method method = sCurrentProcessName;
        if (method == null && !sProcessNameResolved) {
            synchronized (ActivityThreadCompat.class) {
                if (!sProcessNameResolved) {
                    try {
                        method = Class.forName("android.app.ActivityThread")
                                .getDeclaredMethod("currentProcessName");
                        method.setAccessible(true);
                        sCurrentProcessName = method;
                    } catch (Throwable ignored) {
                    } finally {
                        sProcessNameResolved = true;
                    }
                } else {
                    method = sCurrentProcessName;
                }
            }
        }
        if (method != null) {
            try {
                Object value = method.invoke(null);
                if (value instanceof String && !((String) value).isEmpty()) {
                    return (String) value;
                }
            } catch (Throwable ignored) {
            }
        }
        return readCmdline();
    }

    /** 当前进程所属包名（ActivityThread.currentPackageName）；不可用返回 null。 */
    public static String currentPackageName() {
        Method method = sCurrentPackageName;
        if (method == null && !sPackageNameResolved) {
            synchronized (ActivityThreadCompat.class) {
                if (!sPackageNameResolved) {
                    try {
                        method = Class.forName("android.app.ActivityThread")
                                .getDeclaredMethod("currentPackageName");
                        method.setAccessible(true);
                        sCurrentPackageName = method;
                    } catch (Throwable ignored) {
                    } finally {
                        sPackageNameResolved = true;
                    }
                } else {
                    method = sCurrentPackageName;
                }
            }
        }
        if (method != null) {
            try {
                Object value = method.invoke(null);
                if (value instanceof String && !((String) value).isEmpty()) {
                    return (String) value;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** {@code /proc/self/cmdline} 的 argv[0]；读取失败返回空串，避免调用方判空。 */
    public static String cmdline() {
        String value = readCmdline();
        return value != null ? value : "";
    }

    private static String readCmdline() {
        FileInputStream in = null;
        try {
            in = new FileInputStream("/proc/self/cmdline");
            byte[] buf = new byte[256];
            int n = in.read(buf);
            if (n > 0) {
                int end = 0;
                while (end < n && buf[end] != 0 && buf[end] != '\n') {
                    end++;
                }
                return new String(buf, 0, end, "UTF-8");
            }
        } catch (Throwable ignored) {
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }
}
