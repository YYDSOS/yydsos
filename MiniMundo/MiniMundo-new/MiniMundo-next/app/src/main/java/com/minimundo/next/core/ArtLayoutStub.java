package com.minimundo.next.core;

import java.lang.invoke.MethodType;

/**
 * ART 内部结构的 Java 镜像。
 *
 * <p>用途：{@link HiddenApiGate} 需要在不依赖 LSPosed 的前提下改写隐藏 Method
 * 的 artMethod 指针。跨过这一步的唯一信息是若干"隐藏字段在对象内的偏移量"，
 * 而 ART 的字段布局算法（{@code ClassLinker::LinkFields}）对字段按
 * 引用 → long → double → int → float → char → short → boolean → byte 的
 * 类别顺序、各类别内按声明顺序排版。只要镜像类的字段类别集合与前序同类字段
 * 与真实框架类一致，{@code Unsafe.objectFieldOffset} 得到的偏移量就与真实对象
 * 一致，无需知道对象头与字段类别分别占多少字节。</p>
 *
 * <p>字段类型/名称不必与真实类完全相同（同一类别内引用类型彼此等价），
 * 但下列被 {@code getDeclaredField} 直接按名查找的字段名必须精确：
 * {@code Executable.artMethod}、{@code Class.methods}、
 * {@code MethodHandle.artFieldOrMethod}。</p>
 *
 * <p>字段声明顺序按 Android 14 / ART（LineageOS 21 libcore）真实顺序，
 * 镜像的字段类别集合严格对齐：</p>
 * <ul>
 *   <li>{@code AccessibleObject}：securityCheckCache（引用）</li>
 *   <li>{@code Executable}：引用 {parameters, declaringClass,
 *       declaringClassOfOverriddenMethod} + long {artMethod}（其余 int/boolean
 *       属其后类别，不影响 artMethod 偏移，故省略）</li>
 *   <li>{@code Class}：8 引用 + 3 long + 15 数值（全量）</li>
 *   <li>{@code MethodHandle}：3 引用 + long {artFieldOrMethod}</li>
 * </ul>
 */
public final class ArtLayoutStub {

    private ArtLayoutStub() {
    }

    /** 镜像 {@code java.lang.reflect.AccessibleObject} 实例布局。 */
    static class AccessibleObject {
        Object securityCheckCache;
    }

    /** 镜像 {@code java.lang.reflect.Executable} 实例布局。 */
    static class Executable extends AccessibleObject {
        boolean hasRealParameterData;
        Object[] parameters;
        int accessFlags;
        long artMethod;
        java.lang.Class<?> declaringClass;
        java.lang.Class<?> declaringClassOfOverriddenMethod;
        int dexMethodIndex;
    }

    /** 镜像 {@code java.lang.Class} 实例布局（Android 14 / ART，全量 26 字段）。 */
    static class Class {
        ClassLoader classLoader;
        java.lang.Class<?> componentType;
        Object dexCache;
        Object extData;
        Object[] ifTable;
        String name;
        java.lang.Class<?> superClass;
        Object vtable;
        long iFields;
        long methods;
        long sFields;
        int accessFlags;
        int classFlags;
        int classSize;
        int clinitThreadId;
        int dexClassDefIndex;
        int dexTypeIndex;
        int numReferenceInstanceFields;
        int numReferenceStaticFields;
        int objectSize;
        int objectSizeAllocFastPath;
        int primitiveType;
        int referenceInstanceOffsets;
        int status;
        short copiedMethodsOffset;
        short virtualMethodsOffset;
    }

    /** 镜像 {@code java.lang.invoke.MethodHandle} 实例布局。 */
    static class MethodHandle {
        MethodType type;
        MethodHandle asTypeCache;
        MethodHandle cachedSpreadInvoker;
        int handleKind;
        long artFieldOrMethod;
    }

    /**
     * 两个哑方法：用它们在 ArtMethod 数组中的地址差测量 ArtMethod 步长。
     * 二者在 dex 中相邻（仅有一个默认构造 &lt;init&gt; 排在前面），故
     * {@code artMethod(b) - artMethod(a)} 恰为一个 ArtMethod 的跨度。
     */
    static final class NeverCall {
        static int s;
        static int t;

        public static void a() {
            s = 1;
            t = 2;
        }

        public static void b() {
            s = 3;
            t = 4;
        }
    }

    /**
     * "攻击方法"桩：其 {@code artMethod} 字段会被 {@link HiddenApiGate} 反复
     * 改写成目标类的各个真实 ArtMethod 指针，再用它去读名字/发起调用。
     * 用静态方法以免调用时需要接收者。
     */
    static final class InvokeStub {
        public static Object invoke(Object[] args) {
            return null;
        }
    }
}
