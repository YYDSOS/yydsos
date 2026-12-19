package com.minimundo.next.core;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

/**
 * 失败兜底层（Mundo blockade/sm/a 复刻）。
 *
 * <p>Mundo 的策略：系统服务调用失败时按返回类型给默认值（引用类型
 * null、集合空、标量零），业务继续跑——兼容性优先于 fail-fast。
 * 本类是 AMS/PMS 代理共用的兜底出口。</p>
 */
public final class Blockade {

    private Blockade() {
    }

    /** 查询类方法（getXxx/queryXxx/...）失败时返回温和默认值，写操作穿透。 */
    public static Object fallback(Method method, Throwable cause) {
        String name = method.getName();
        if (!isQuery(name)) {
            return null;
        }
        // check* 一律穿透异常：默认值有错误语义——checkPackage/checkPermission
        // 返 0/false 会被调用方解读成 root uid（uid 0）或"有权限"，比
        // SecurityException 更危险，也留下可检测痕迹。
        // 语义级伪造优先于类型默认：空集会被前台检测/保活逻辑当成异常环境，
        // 需要返回能通过业务逻辑判断的数据。
        if ("getRunningAppProcesses".equals(name)) {
            Object v = fakeRunningAppProcesses();
            if (v != null) {
                android.util.Log.w("MiniMundo", "blockade getRunningAppProcesses"
                        + " -> fake self record (" + cause.getClass().getSimpleName() + ")");
                return v;
            }
        }
        // 卷列表空数组会破坏启动流程（Environment.getExternalStorage
        // Directory 无条件读 storageVolumes[0]，目标在 <clinit> 中访问时
        // 会 ArrayIndexOutOfBoundsException crash loop）。SecurityException 时退回
        // 宿主进程自身的真实卷列表：StorageVolume 对象与包名无关，主卷
        // /storage/emulated/0 恒存在，path 已由 StorageVolumeHandler 指向沙箱。
        if ("getVolumeList".equals(name)
                && method.getReturnType() == android.os.storage.StorageVolume[].class) {
            Object v = hostVolumes();
            if (v != null) {
                android.util.Log.w("MiniMundo", "blockade getVolumeList"
                        + " -> host real volumes (" + cause.getClass().getSimpleName() + ")");
                return v;
            }
        }
        Class<?> rt = method.getReturnType();
        Object v = defaultFor(rt);
        // 拒绝日志按方法名只打一次：getHistoricalProcessExitReasons
        // 等查询类调用频率高，SecurityException 全文重复打印既刷屏又
        // 拖慢调用（日志 IO）。
        if (BLOCKADE_LOGGED.add(name)) {
            android.util.Log.w("MiniMundo", "blockade " + name + " -> "
                    + (v == null ? "null" : v.getClass().getSimpleName())
                    + " (" + cause.getClass().getSimpleName() + ": " + cause.getMessage() + ")");
        } else {
            android.util.Log.v("MiniMundo", "blockade " + name + " (repeat)");
        }
        return v;
    }

    /** 已打过完整拒绝日志的方法名。 */
    private static final java.util.Set<String> BLOCKADE_LOGGED =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /** 宿主进程自身的真实卷列表（跨包名无差异，主卷恒存在）。 */
    private static Object hostVolumes() {
        try {
            android.content.Context host = Engine.context();
            if (host == null) {
                return null;
            }
            android.os.storage.StorageManager sm =
                    host.getSystemService(android.os.storage.StorageManager.class);
            if (sm == null) {
                return null;
            }
            java.util.List<android.os.storage.StorageVolume> vols = sm.getStorageVolumes();
            return vols.toArray(new android.os.storage.StorageVolume[0]);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 伪造"本进程在跑"的进程记录：目标 app 的前台检测（对比 pid/processName）
     * 与保活逻辑需要看到自己。importance 取缓存值（后台常驻进程的正常
     * 取值，前台值反而在"后台进程自称前台"检测里露馅），processName 用
     * 目标身份。
     *
     * <p>processName 优先取克隆目标：{@link VIdentity#processName()} 读
     * {@code /proc/self/cmdline}，而 {@code Process.setArgV0} 在某些 ROM 上
     * 不生效或被内核拒绝，此时会回落到宿主真实进程名
     * {@code com.minimundo.next:target}，正是检测方要抓的特征。目标包名
     * 是恒定值，不依赖 cmdline 改写是否成功。</p>
     */
    private static Object fakeRunningAppProcesses() {
        try {
            String name = com.minimundo.next.clone.CloneConfig.target();
            if (name == null) {
                name = VIdentity.processName();
            }
            android.app.ActivityManager.RunningAppProcessInfo info =
                    new android.app.ActivityManager.RunningAppProcessInfo(
                            name,
                            android.os.Process.myPid(), null);
            info.importance = android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED;
            info.uid = android.os.Process.myUid();
            java.util.List<Object> list = new java.util.ArrayList<>();
            list.add(info);
            return list;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isQuery(String name) {
        return name.startsWith("get") || name.startsWith("query")
                || name.startsWith("find") || name.startsWith("has")
                || name.startsWith("is") || name.startsWith("check");
    }

    private static Object defaultFor(Class<?> rt) {
        if (rt == boolean.class) return Boolean.FALSE;
        if (rt == int.class) return 0;
        if (rt == long.class) return 0L;
        if (List.class.isAssignableFrom(rt)) {
            return new java.util.ArrayList<>();
        }
        if (Map.class.isAssignableFrom(rt)) {
            // 返回 ArrayList 会在调用方 (Map) 强转时 ClassCastException。
            return new java.util.HashMap<>();
        }
        if (java.util.Set.class.isAssignableFrom(rt)) {
            return new java.util.HashSet<>();
        }
        if (rt.isArray()) {
            return java.lang.reflect.Array.newInstance(rt.getComponentType(), 0);
        }
        if (!rt.isPrimitive() && rt != String.class && rt != void.class) {
            // Mundo blockade：ParceledListSlice 空切片
            String n = rt.getName();
            if (n.endsWith("ParceledListSlice")) {
                try {
                    return rt.getConstructor(List.class).newInstance(new java.util.ArrayList<>());
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }
}
