package com.minimundo.next.clone;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 反射工具（MiniMundo 克隆层专用）。
 *
 * <p>目标几乎全是框架隐藏成员（Instrumentation / LoadedApk / ActivityThread /
 * ClientTransaction），调用方负责把调用包进 hidden API 豁免后的上下文。命中失败
 * 静默返回——ROM 差异导致的"字段不存在"不应让框架崩溃，与 Mundo blockade
 * 的兜底哲学一致。</p>
 *
 * <p>成员查找结果按 {@code 类全名#成员名} 缓存：IWindowSession /
 * IContentProvider 代理在每帧渲染、每次触摸上都会走 {@link #get}/{@link #set}
 * 改写 AttributionSource，无缓存时每次都要沿继承链
 * {@code getDeclaredField + setAccessible}（输入法弹起期间每秒可达上千次），
 * 是卡顿的直接来源。查找失败同样缓存：定制 ROM 上不存在的字段（如 Honor 的
 * {@code AppWidgetManager.sService}）每次重试都要抛一次
 * {@code NoSuchFieldException}，热路径反复探测会持续产生异常与日志噪声。</p>
 */
public final class Reflect {

    private static final ConcurrentHashMap<String, Field> FIELD_CACHE =
            new ConcurrentHashMap<>();
    /** 仅按声明类查找（不沿继承链）的字段缓存，供层级遍历使用。 */
    private static final ConcurrentHashMap<String, Field> DECLARED_CACHE =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Method> METHOD_CACHE =
            new ConcurrentHashMap<>();
    /**
     * 查找失败标记。键带前缀区分语义：{@code F:} 沿继承链查字段、
     * {@code D:} 仅声明类、{@code M:} 查方法，避免不同语义的 miss 互相污染。
     */
    private static final Set<String> MISSES =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private Reflect() {
    }

    private static String fieldKey(Class<?> clazz, String name) {
        return "F:" + clazz.getName() + "#" + name;
    }

    private static String declaredKey(Class<?> clazz, String name) {
        return "D:" + clazz.getName() + "#" + name;
    }

    private static String methodKey(Class<?> clazz, String name, Class<?>[] params) {
        StringBuilder key = new StringBuilder("M:")
                .append(clazz.getName()).append('#').append(name);
        for (Class<?> p : params) {
            key.append(':').append(p.getName());
        }
        return key.toString();
    }

    /** 沿继承链查字段并解除访问限制；找不到返回 null。结果（含失败）带缓存。 */
    public static Field findField(Class<?> clazz, String name) {
        String key = fieldKey(clazz, name);
        Field cached = FIELD_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        if (MISSES.contains(key)) {
            return null;
        }
        for (Class<?> c = clazz; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                FIELD_CACHE.put(key, f);
                return f;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable t) {
                // setAccessible 失败（hidden API 未豁免等）不写负缓存：
                // 豁免状态可能在进程后期才生效，避免把可用字段永久判死。
                return null;
            }
        }
        MISSES.add(key);
        return null;
    }

    /** 只查 {@code clazz} 自身声明的字段（不沿继承链）；找不到返回 null。结果带缓存。 */
    public static Field declaredField(Class<?> clazz, String name) {
        String key = declaredKey(clazz, name);
        Field cached = DECLARED_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        if (MISSES.contains(key)) {
            return null;
        }
        try {
            Field f = clazz.getDeclaredField(name);
            f.setAccessible(true);
            DECLARED_CACHE.put(key, f);
            return f;
        } catch (NoSuchFieldException ignored) {
            MISSES.add(key);
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 沿继承链查方法并解除访问限制；找不到返回 null。结果（含失败）带缓存。 */
    public static Method findMethod(Class<?> clazz, String name, Class<?>... params) {
        String key = methodKey(clazz, name, params);
        Method cached = METHOD_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        if (MISSES.contains(key)) {
            return null;
        }
        for (Class<?> c = clazz; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                METHOD_CACHE.put(key, m);
                return m;
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable t) {
                return null;
            }
        }
        MISSES.add(key);
        return null;
    }

    /**
     * 取字段值。{@code target} 传 {@code Class} 时按静态字段处理——{@code Class}
     * 对象自身的 {@code getClass} 是 {@code java.lang.Class}，直接用它查会永远
     * 找不到目标字段。
     */
    public static Object get(Object target, String name) {
        try {
            Class<?> owner = target instanceof Class ? (Class<?>) target : target.getClass();
            Field f = findField(owner, name);
            return f != null ? f.get(target) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 写字段值；{@code target} 可传 {@code Class}（静态字段，见 {@link #get}）。 */
    public static boolean set(Object target, String name, Object value) {
        try {
            Class<?> owner = target instanceof Class ? (Class<?>) target : target.getClass();
            Field f = findField(owner, name);
            if (f == null) {
                return false;
            }
            f.set(target, value);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 继承链上同名字段全部写入（Activity/ContextThemeWrapper 资源、主题存在遮蔽）。 */
    public static void setAllInHierarchy(Object target, String name, Object value) {
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            Field f = declaredField(c, name);
            if (f == null) {
                continue;
            }
            try {
                f.set(target, value);
            } catch (Throwable ignored) {
            }
        }
    }

    public static Object invokeNoArg(Object target, String name) {
        try {
            Method m = findMethod(target.getClass(), name);
            return m != null ? m.invoke(target) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
