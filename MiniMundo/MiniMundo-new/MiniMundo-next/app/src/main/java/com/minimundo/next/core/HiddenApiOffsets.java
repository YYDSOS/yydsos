package com.minimundo.next.core;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;

import sun.misc.Unsafe;

/**
 * 布局探测助手。
 *
 * <p>在不解析 ArtMethod 内部布局的前提下，为"指针漫步"准备四个量：</p>
 * <ol>
 *   <li>{@link #artMethodOffset}：{@code Executable.artMethod} 在任意
 *       {@link Method} 对象内的偏移，用来把桩方法的 artMethod 指针改到别处；</li>
 *   <li>{@link #stride}：相邻 ArtMethod 的跨度，由 {@code NeverCall.a/b}
 *       两个相邻方法的指针差测得；</li>
 *   <li>{@link #count}：目标类 ArtMethod 数组的元素个数（LengthPrefixedArray
 *       头部首字段）；</li>
 *   <li>{@link #base}：数组首元素地址，使 {@code base + i * stride} 恰为第 i 个
 *       ArtMethod 的地址。</li>
 * </ol>
 *
 * <p>{@code base} 由 {@code NeverCall} 的方法数组指针反推：{@code a} 距其数组
 * 起点的偏移为 {@code header + index(a) * stride}，其中 {@code header} 是
 * LengthPrefixedArray 头部（小于 stride），故 {@code header = offset % stride}，
 * 目标类基址 {@code base = target.methods + header}。此式不依赖 {@code a}
 * 在数组中的具体下标，比原版按固定下标推导更抗 dex 重排。</p>
 */
final class HiddenApiOffsets {

    final long artMethodOffset;
    final long stride;
    final int count;
    final long base;
    final Method scratch;

    HiddenApiOffsets(Unsafe unsafe, Class<?> target) throws Throwable {
        this.artMethodOffset = unsafe.objectFieldOffset(
                ArtLayoutStub.Executable.class.getDeclaredField("artMethod"));
        long mhArtOffset = unsafe.objectFieldOffset(
                ArtLayoutStub.MethodHandle.class.getDeclaredField("artFieldOrMethod"));

        MethodHandles.Lookup lookup = MethodHandles.lookup();
        Method a = ArtLayoutStub.NeverCall.class.getDeclaredMethod("a");
        a.setAccessible(true);
        long artMethodA = unsafe.getLong(lookup.unreflect(a), mhArtOffset);
        Method b = ArtLayoutStub.NeverCall.class.getDeclaredMethod("b");
        b.setAccessible(true);
        long artMethodB = unsafe.getLong(lookup.unreflect(b), mhArtOffset);

        long stride = artMethodB - artMethodA;
        if (stride <= 0) {
            throw new IllegalStateException("bad ArtMethod stride: " + stride);
        }
        this.stride = stride;

        Method scratch = ArtLayoutStub.InvokeStub.class
                .getDeclaredMethod("invoke", Object[].class);
        scratch.setAccessible(true);
        this.scratch = scratch;

        long classMethodsOffset = unsafe.objectFieldOffset(
                ArtLayoutStub.Class.class.getDeclaredField("methods"));
        long targetMethods = unsafe.getLong(target, classMethodsOffset);
        if (targetMethods == 0) {
            throw new IllegalStateException("target has no methods array: " + target);
        }
        this.count = unsafe.getInt(targetMethods);

        long neverCallMethods = unsafe.getLong(ArtLayoutStub.NeverCall.class,
                classMethodsOffset);
        long offsetOfA = artMethodA - neverCallMethods;
        long header = ((offsetOfA % stride) + stride) % stride;
        this.base = targetMethods + header;
    }

    /** 把桩方法的 artMethod 指向目标类第 {@code index} 个方法。 */
    void pointAt(int index, Unsafe unsafe) {
        unsafe.putLong(scratch, artMethodOffset, base + index * stride);
    }
}
