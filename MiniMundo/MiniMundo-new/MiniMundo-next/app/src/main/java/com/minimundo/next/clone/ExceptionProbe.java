package com.minimundo.next.clone;

import android.app.Activity;
import android.util.Log;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 被吞异常取证：{@code catch (Throwable unused) { finish(); }} 类目标的现场还原。
 *
 * <p>部分目标（dv.adm 的 com.dv.get.Main 实测）在 onCreate 里包一层
 * {@code try { ...布局/初始化... } catch (Throwable unused) { finish(); }}：
 * 异常被静默吞掉，logcat 无任何痕迹，finish trace 只指到 catch 块本身。初始化
 * 代码是确定性的——onCreate 返回且 isFinishing()=true 时对 activity 类的
 * 私有/包级无参实例方法逐个反射重放，首个复现的异常就是被吞的异常。</p>
 *
 * <p>防误伤两道闸：闪屏页设计上就在 onCreate 内 finish（转跳下一页），重放会
 * 造成重复初始化甚至重复启动，因此仅当 onCreate 期间没有发生过一次"目标
 * Activity 真启动"（见 {@link CloneConfig#targetActivityStarts()}）才探测；且
 * 每个类每进程只探测一次。</p>
 */
public final class ExceptionProbe {

    private static final String TAG = "MiniMundo";

    /** 单次探测的重放方法数上限（防超大类拖慢主线程）。 */
    static final int MAX_METHODS = 40;
    /** 异常日志条数上限（防连环失败刷屏）。 */
    private static final int MAX_LOGS = 8;

    private static final AtomicInteger sLogs = new AtomicInteger();
    private static final Set<String> PROBED = new HashSet<>();

    private ExceptionProbe() {
    }

    public static void probeSilentFinish(Activity activity) {
        Class<?> cls = activity.getClass();
        synchronized (PROBED) {
            if (!PROBED.add(cls.getName())) {
                return;
            }
        }
        int done = 0;
        int threw = 0;
        for (Method m : cls.getDeclaredMethods()) {
            if (done >= MAX_METHODS) {
                break;
            }
            if (!probeCandidate(m)) {
                continue;
            }
            done++;
            try {
                m.setAccessible(true);
                m.invoke(activity);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                logThrew("probe " + m.getName() + " threw", cause);
                probeClassInit(activity, cause);
                threw++;
            } catch (Throwable t) {
                logThrew("probe " + m.getName() + " invoke failed", t);
                threw++;
            }
        }
        Log.i(TAG, "probe done: " + cls.getName()
                + " methods=" + done + " threw=" + threw);
        probeBindingInflate(activity);
    }

    /**
     * ViewBinding 型绑定工厂探测：dv.adm 现场里 onCreate 的
     * {@code binding = Binding.b(getLayoutInflater())} 抛出后 {@code this.o}
     * 恒为 null，重放私有方法只能看到二次 NPE。这里按"字段类型 = 绑定类、
     * 带静态 {@code inflate(LayoutInflater|Context)} 工厂"的形状识别绑定类，
     * 用同一个 inflater 重新膨胀一次，原始异常（含 InflateException 的
     * 具体行号/missing view id）原样打印。
     */
    private static void probeBindingInflate(Activity activity) {
        int tried = 0;
        for (java.lang.reflect.Field f : activity.getClass().getDeclaredFields()) {
            if (tried >= 3) {
                break;
            }
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            Class<?> type = f.getType();
            if (type.isPrimitive() || type.isArray()
                    || type.getName().startsWith("java.")
                    || type.getName().startsWith("android.")) {
                continue;
            }
            java.lang.reflect.Method factory = findInflaterFactory(type);
            if (factory == null) {
                continue;
            }
            tried++;
            try {
                factory.setAccessible(true);
                Object inflated = factory.invoke(null, activity.getLayoutInflater());
                Log.i(TAG, "probe inflate " + type.getName() + " -> ok " + inflated);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                logThrew("probe inflate " + type.getName() + " threw", cause);
            } catch (Throwable t) {
                logThrew("probe inflate " + type.getName() + " invoke failed", t);
            }
        }
    }

    /** 绑定类上的静态工厂：单参 {@code LayoutInflater} 或 {@code Context}，返回自身类型。 */
    static java.lang.reflect.Method findInflaterFactory(Class<?> type) {
        for (java.lang.reflect.Method m : type.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() != type) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 1
                    && (p[0] == android.view.LayoutInflater.class
                    || p[0] == android.content.Context.class)) {
                return m;
            }
        }
        return null;
    }

    /**
     * 重放候选：私有/包级、无参、返回 void 的非静态实例方法；跳过生命周期
     * 回调（onXxx）、合成方法与 lambda（synthetic/bridge/access$/lambda$/xx$）。
     */
    static boolean probeCandidate(Method m) {
        int mod = m.getModifiers();
        if (Modifier.isStatic(mod) || Modifier.isPublic(mod)
                || m.isSynthetic() || m.isBridge()) {
            return false;
        }
        if (m.getParameterCount() != 0 || m.getReturnType() != void.class) {
            return false;
        }
        String name = m.getName();
        return !name.startsWith("on") && !name.startsWith("access$")
                && name.indexOf('$') < 0;
    }

    /**
     * 重放命中类初始化异常时的补测：ExceptionInInitializerError 直接取 cause
     * （第一手 &lt;clinit&gt; 异常）；NoClassDefFoundError 说明 &lt;clinit&gt; 早已失败，
     * 重新 forName 尽力取回记录的原始异常。
     */
    private static void probeClassInit(Activity activity, Throwable cause) {
        if (cause instanceof ExceptionInInitializerError) {
            Throwable c = cause.getCause();
            if (c != null) {
                logThrew("probe <clinit> threw", c);
            }
            return;
        }
        if (!(cause instanceof NoClassDefFoundError)) {
            return;
        }
        String name = cause.getMessage();
        if (name == null) {
            return;
        }
        name = name.replace('/', '.').trim();
        int sp = name.indexOf(' ');
        if (sp > 0) {
            name = name.substring(0, sp);
        }
        if (name.length() == 0 || name.length() > 200) {
            return;
        }
        try {
            Class.forName(name, true, activity.getClass().getClassLoader());
        } catch (Throwable t) {
            Throwable first = t instanceof ExceptionInInitializerError
                    ? ((ExceptionInInitializerError) t).getCause() : null;
            logThrew("probe <clinit> " + name + " threw", first != null ? first : t);
        }
    }

    private static void logThrew(String msg, Throwable t) {
        if (sLogs.incrementAndGet() > MAX_LOGS) {
            return;
        }
        Log.w(TAG, msg, t);
    }
}
