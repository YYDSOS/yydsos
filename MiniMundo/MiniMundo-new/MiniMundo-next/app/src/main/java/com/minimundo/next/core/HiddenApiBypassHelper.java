package com.minimundo.next.core;

import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * ART 内部结构的 Java 镜像（LSP AndroidHiddenApiBypass 的 Helper 移植版）。
 *
 * <p>与 {@link ArtLayoutStub} 功能等价，但字段集合更精简，专为
 * {@link HiddenApiBypass} 的指针漫步设计：测 {@code ArtMethod} 步长、
 * 读 {@code Class.methods}/{@code Class.iFields}/{@code Class.sFields}
 * 偏移、改写 {@code MethodHandle.artFieldOrMethod}。
 *
 * <p>字段类别与声明顺序对齐 ART 真实布局，{@code objectFieldOffset}
 * 只依赖类别序列与同类别内相对顺序，字段名仅用于 {@code getDeclaredField}
 * 直接查找（{@code artMethod}、{@code methods}、{@code iFields}、
 * {@code sFields}、{@code artFieldOrMethod} 必须精确）。</p>
 */
public final class HiddenApiBypassHelper {

    static final Set<String> signaturePrefixes = new HashSet<>();
    private static long[] cachedOffsetData;

    public static long[] getCachedOffsetData() {
        return cachedOffsetData;
    }

    public static void setCachedOffsetData(long[] data) {
        if (cachedOffsetData == null && data.length == 6) {
            cachedOffsetData = data;
        } else {
            throw new IllegalArgumentException();
        }
    }

    static boolean checkArgsForInvokeMethod(java.lang.Class<?>[] params, Object[] args) {
        if (params.length != args.length) {
            return false;
        }
        for (int i = 0; i < params.length; ++i) {
            if (params[i].isPrimitive()) {
                if (params[i] == int.class && !(args[i] instanceof Integer)) {
                    return false;
                } else if (params[i] == byte.class && !(args[i] instanceof Byte)) {
                    return false;
                } else if (params[i] == char.class && !(args[i] instanceof Character)) {
                    return false;
                } else if (params[i] == boolean.class && !(args[i] instanceof Boolean)) {
                    return false;
                } else if (params[i] == double.class && !(args[i] instanceof Double)) {
                    return false;
                } else if (params[i] == float.class && !(args[i] instanceof Float)) {
                    return false;
                } else if (params[i] == long.class && !(args[i] instanceof Long)) {
                    return false;
                } else if (params[i] == short.class && !(args[i] instanceof Short)) {
                    return false;
                }
            } else if (args[i] != null && !params[i].isInstance(args[i])) {
                return false;
            }
        }
        return true;
    }

    static void clearExemptions() {
        signaturePrefixes.clear();
    }

    static String[] exemptionsArray() {
        String[] out = new String[signaturePrefixes.size()];
        signaturePrefixes.toArray(out);
        return out;
    }

    static void addExemptions(String... prefixes) {
        signaturePrefixes.addAll(Arrays.asList(prefixes));
    }

    @SuppressWarnings("unused")
    static final class MethodHandle {
        private final MethodType type = null;
        private MethodType nominalType;
        private MethodHandle cachedSpreadInvoker;
        protected final int handleKind = 0;
        protected final long artFieldOrMethod = 0;
    }

    static final class Class {
        private transient java.lang.ClassLoader classLoader;
        private transient java.lang.Class<?> componentType;
        private transient Object dexCache;
        private transient Object extData;
        private transient Object[] ifTable;
        private transient String name;
        private transient java.lang.Class<?> superClass;
        private transient Object vtable;
        private transient long iFields;
        private transient long methods;
        private transient long sFields;
        private transient int accessFlags;
        private transient int classFlags;
        private transient int classSize;
        private transient int clinitThreadId;
        private transient int dexClassDefIndex;
        private transient int dexTypeIndex;
        private transient int numReferenceInstanceFields;
        private transient int numReferenceStaticFields;
        private transient int objectSize;
        private transient int objectSizeAllocFastPath;
        private transient int primitiveType;
        private transient int referenceInstanceOffsets;
        private transient int status;
        private transient short copiedMethodsOffset;
        private transient short virtualMethodsOffset;
    }

    static class AccessibleObject {
        private boolean override;
    }

    static final class Executable extends AccessibleObject {
        private Class declaringClass;
        private Class declaringClassOfOverriddenMethod;
        private Object[] parameters;
        private long artMethod;
        private int accessFlags;
    }

    static final class Field extends AccessibleObject {
        private int accessFlags;
        private Class declaringClass;
        private int artFieldIndex;
        private int offset;
        private Class type;
    }

    @SuppressWarnings("EmptyMethod")
    static final class NeverCall {
        private static void a() {
        }

        private static void b() {
        }

        // 备选相邻对：dex 重排/布局异常时 a/b 指针差不可信，c/d 提供
        // b:c、c:d 两条候选路径（HiddenApiBypass.readOffsetDataRT 按序尝试）。
        private static void c() {
        }

        private static void d() {
        }

        private static int s;
        private static int t;
        private int i;
        private int j;
    }

    static final class InvokeStub {
        private static Object invoke(Object... args) {
            throw new IllegalStateException("Failed to invoke the method");
        }

        private InvokeStub(Object... args) {
            throw new IllegalStateException("Failed to new a instance");
        }
    }

    private HiddenApiBypassHelper() {
    }
}
