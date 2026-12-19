package com.minimundo.next.core;

import dalvik.system.PathClassLoader;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;

/**
 * {@link dalvik.system.PathClassLoader} 的 ART 克隆载体（LSP CoreOjClassLoader
 * 移植版），用于在无 MethodHandle 字段支持时经 classloader 路径物化字段。
 *
 * <p>用 boot classpath 首段（core-oj.jar）另起一个类加载器，使
 * {@code java.lang.*} 类型被加载第二份；对 {@code Executable/MethodHandle/Class/Field}
 * 四类则改由 {@link HiddenApiBypassHelper} 的镜像类提供，使 {@code objectFieldOffset}
 * 读到的字段布局与真实 ART 类一致，供 {@link HiddenApiBypass#getFieldsFromClassLoader}
 * 使用。无 gradle 依赖、无 {@code androidx}、无 {@code stub.*} 包。</p>
 */
final class CoreOjClassLoader extends PathClassLoader {
    private final boolean useHelperStubs;

    static String getBootClassPath() {
        String bootClassPath = System.getProperty("java.boot.class.path", "");
        return bootClassPath == null ? "" : bootClassPath;
    }

    private static String getCoreOjPath() {
        String path = getBootClassPath();
        int idx = path.indexOf(':');
        return idx < 0 ? path : path.substring(0, idx);
    }

    CoreOjClassLoader() {
        this(getCoreOjPath(), null, true);
    }

    CoreOjClassLoader(String path) {
        this(path, null, true);
    }

    CoreOjClassLoader(String path, ClassLoader parent) {
        this(path, parent, false);
    }

    private CoreOjClassLoader(String path, ClassLoader parent, boolean useHelperStubs) {
        super(path, parent);
        this.useHelperStubs = useHelperStubs;
    }

    @Override
    public Class<?> loadClass(String name) throws ClassNotFoundException {
        if (Object.class.getName().equals(name)) {
            return Object.class;
        }
        try {
            return findClass(name);
        } catch (ClassNotFoundException ignored) {
            // 旧版 ART 下 core-oj 内没有该类的字节码，落到父加载器
        }
        if (!useHelperStubs) {
            return super.loadClass(name);
        }
        if (Executable.class.getName().equals(name)) {
            return HiddenApiBypassHelper.Executable.class;
        } else if (MethodHandle.class.getName().equals(name)) {
            return HiddenApiBypassHelper.MethodHandle.class;
        } else if (Class.class.getName().equals(name)) {
            return HiddenApiBypassHelper.Class.class;
        } else if (Field.class.getName().equals(name)) {
            return HiddenApiBypassHelper.Field.class;
        }
        return super.loadClass(name);
    }
}
