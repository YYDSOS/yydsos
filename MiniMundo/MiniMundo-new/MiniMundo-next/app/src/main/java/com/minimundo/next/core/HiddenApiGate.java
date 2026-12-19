package com.minimundo.next.core;

import android.os.Build;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import sun.misc.Unsafe;

/**
 * Hidden API 全量豁免。
 *
 * <p>目标：在进程最早入口拿到 {@link sun.misc.Unsafe}，再用"指针漫步"定位
 * {@code dalvik.system.VMRuntime} 的 {@code getRuntime} /
 * {@code setHiddenApiExemptions(String[])} 两个隐藏方法并调用之，最终
 * {@code setHiddenApiExemptions(["L"])} 实现全量豁免。全程不依赖
 * org.lsposed.hiddenapibypass，也不直接反射调用 VMRuntime 的隐藏方法。</p>
 *
 * <p>为什么可行：隐藏 API 拦截发生在"经反射取得隐藏成员"或
 * {@code setAccessible} 的时点，而 {@code Method.invoke} / {@code Method.getName}
 * 只是读取 {@code Executable.artMethod} 指针指向的真实 ArtMethod。因此把
 * 一个自有 {@link ArtLayoutStub.InvokeStub} 桩方法的 artMethod 指针改写成
 * VMRuntime 某方法的 ArtMethod，再对该桩调用 invoke，即等价于调用了那个隐藏
 * 方法，且不会触发拦截。</p>
 */
public final class HiddenApiGate {

    private static final String TAG = "MiniMundo";
    private static final Object[] NO_ARGS = new Object[0];
    private static final Class<?>[] NO_PARAMS = new Class<?>[0];

    private static volatile Unsafe sUnsafe;
    private static volatile boolean sDone;

    private HiddenApiGate() {
    }

    /** 幂等执行；任何异常都吞咽（与 Mundo blockade 兜底哲学一致）。 */
    public static void bypass() {
        if (sDone) {
            return;
        }
        sDone = true;
        if (Build.VERSION.SDK_INT < 28) {
            return;
        }
        try {
            Unsafe unsafe = unsafe();
            if (unsafe == null) {
                Log.w(TAG, "hidden api bypass skipped: no Unsafe");
                return;
            }
            Class<?> vmRuntime = Class.forName("dalvik.system.VMRuntime");
            HiddenApiOffsets off = new HiddenApiOffsets(unsafe, vmRuntime);

            Object runtime = null;
            for (int i = 0; i < off.count; i++) {
                off.pointAt(i, unsafe);
                if ("getRuntime".equals(off.scratch.getName())) {
                    runtime = off.scratch.invoke(null, NO_ARGS);
                    break;
                }
            }
            if (runtime == null) {
                Log.w(TAG, "hidden api bypass failed: getRuntime not found");
                return;
            }

            // setHiddenApiExemptions(String[])：单个 String[] 参数。作为 Object 传入，
            // 经 Method.invoke 的 varargs 变成一个长度 1 的参数数组，元素即该 String[]。
            String[] exemptions = new String[]{"L"};
            for (int i = 0; i < off.count; i++) {
                off.pointAt(i, unsafe);
                if ("setHiddenApiExemptions".equals(off.scratch.getName())) {
                    off.scratch.invoke(runtime, (Object) exemptions);
                    Log.i(TAG, "hidden api fully exempted (Mundo-style, stride="
                            + off.stride + ", methods=" + off.count + ")");
                    return;
                }
            }
            Log.w(TAG, "hidden api bypass failed: setHiddenApiExemptions not found");
        } catch (Throwable t) {
            Log.w(TAG, "hidden api bypass failed", t);
        }
    }

    /** 获取 {@link Unsafe}：优先 {@code getUnsafe}，退化到 {@code theUnsafe} 字段。 */
    private static Unsafe unsafe() {
        Unsafe u = sUnsafe;
        if (u != null) {
            return u;
        }
        try {
            Method m = Unsafe.class.getDeclaredMethod("getUnsafe", NO_PARAMS);
            m.setAccessible(true);
            u = (Unsafe) m.invoke(null, NO_ARGS);
        } catch (Throwable ignored) {
        }
        if (u == null) {
            try {
                Field f = Unsafe.class.getDeclaredField("theUnsafe");
                f.setAccessible(true);
                u = (Unsafe) f.get(null);
            } catch (Throwable ignored) {
            }
        }
        sUnsafe = u;
        return u;
    }
}
