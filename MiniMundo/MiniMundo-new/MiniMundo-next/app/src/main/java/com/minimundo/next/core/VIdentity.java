package com.minimundo.next.core;

import android.os.Process;
import android.util.Log;

/**
 * 进程身份工具。
 *
 * <p>宿主 uid 的包列表改写。系统侧各类归属校验（AMS/AppOps/WMS 的
 * checkPackage）依赖"uid 下有哪些包"，客户端逐点改写 callingPackage 漏一处
 * 就会 SecurityException。</p>
 *
 * <p>克隆进程里只报目标包：目标侧判定多开最省事的一条就是
 * {@code getPackagesForUid(Process.myUid()).length > 1}，把宿主包并进去
 * 等于自报家门。宿主自身进程（未配置目标）返回空表，透传系统原值。</p>
 */
public final class VIdentity {

    /**
     * 结果缓存——本方法在 AMS/PMS 代理的高频路径上（系统各处
     * checkPackage 都会调），逐次构建 LinkedHashSet + toArray 开销明显。
     * 克隆配置与进程名在进程内恒定，首次构建后直接复用。
     *
     * <p>使用 sentinel 标记初始化状态：{@code null} = 未初始化（持续重试），
     * {@link #UNINITIALIZED} = 初始化失败（CloneConfig 不可用），
     * 非空数组 = 成功构建的包名列表（含可能为空的结果）。</p>
     */
    private static volatile String[] sHostPkgs;

    /** 哨兵：表示 CloneConfig 初始化失败，不应重试（避免早期反复 catch 异常）。 */
    private static final String[] UNINITIALIZED = new String[0];

    /**
     * 宿主 uid 的包列表改写。非宿主 uid 返回 null（透传系统原值）。
     *
     * <p>调用时序说明：在 Engine.provider 安装阶段之前，{@code CloneConfig}
     * 可能尚未完成读取，此时返回 null 透传系统原值；直到配置就绪后
     * 首次成功构建才写入缓存，后续调用直接复用。</p>
     */
    public static String[] packagesForUid(int uid) {
        if (uid != Process.myUid()) {
            return null;
        }
        String[] cached = sHostPkgs;
        // UNINITIALIZED：CloneConfig 异常，不再重试，透传系统原值。
        if (cached == UNINITIALIZED) {
            return null;
        }
        // null：尚未初始化，当前调用尝试构建一次；构建失败则下次仍会重试。
        if (cached == null) {
            try {
                cached = buildHostPkgs();
            } catch (Throwable t) {
                // 构建失败时不设置哨兵，保留重试机会（CloneConfig 可能在
                // attachBaseContext 后才会就绪）。
                Log.v("MiniMundo", "VIdentity buildHostPkgs retry: " + t.toString());
                return null;
            }
            // 双重检查：另一个线程可能已写入结果。
            if (sHostPkgs == null) {
                sHostPkgs = cached;
            }
        }
        // 空数组表示"克隆进程但目标包名为空"，透传系统原值；
        // 非空数组即为改写后的包名列表。
        return cached;
    }

    private static String[] buildHostPkgs() {
        // 克隆进程里只报目标包：宿主包一旦同时出现在本 uid 的包列表里，
        // 目标一行 getPackagesForUid(Process.myUid()).length > 1 就能判定
        // 自己跑在多开/沙箱里。宿主自身进程（无目标配置）返回空表，透传
        // 系统原值。
        String target = null;
        try {
            if (com.minimundo.next.clone.CloneConfig.enabled()) {
                target = com.minimundo.next.clone.CloneConfig.target();
            }
        } catch (Throwable ignored) {
        }
        if (target != null && !target.isEmpty()) {
            return new String[]{target};
        }
        return new String[0];
    }

    /** 本进程名（/proc/self/cmdline）。 */
    public static String processName() {
        try (java.io.FileInputStream in = new java.io.FileInputStream("/proc/self/cmdline")) {
            // 512 字节覆盖超长包名，避免截断丢标记。
            byte[] b = new byte[512];
            int n = in.read(b);
            return n > 0 ? new String(b, 0, n).trim() : "?";
        } catch (Throwable t) {
            return "?";
        }
    }
}
