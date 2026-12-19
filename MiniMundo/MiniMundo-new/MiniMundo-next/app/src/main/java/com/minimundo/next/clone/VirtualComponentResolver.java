package com.minimundo.next.clone;

import android.content.pm.ActivityInfo;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 虚拟包组件解析器缓存（任务 3.2）：为虚拟目标提供四大组件查询，避免回退到
 * 真实同包名安装而混用版本。进程内按包名缓存 {@link
 * VirtualPackageParser.VirtualManifest}，供事务桥的 ActivityInfo 换绑、
 * launcher 解析与 receiver/service/provider 分配使用。
 *
 * <p>组件元数据以虚拟包为权威来源：即使系统里存在同名真实安装，这里也只读
 * 虚拟清单里解析出的组件，保证不混用版本。</p>
 */
public final class VirtualComponentResolver {

    private static final ConcurrentHashMap<String, VirtualPackageParser.VirtualManifest> MANIFESTS =
            new ConcurrentHashMap<>();

    private VirtualComponentResolver() {
    }

    /** 解析并缓存指定虚拟包的清单；失败返回 null（不抛给调用方）。 */
    public static VirtualPackageParser.VirtualManifest load(VirtualPackageStore store,
            String packageName) {
        if (store == null || packageName == null || !store.isVirtual(packageName)) {
            return null;
        }
        VirtualPackageParser.VirtualManifest cached = MANIFESTS.get(packageName);
        if (cached != null) {
            return cached;
        }
        try {
            VirtualPackageStore.Record record = store.get(packageName);
            if (record == null) {
                return null;
            }
            VirtualPackageParser.VirtualManifest parsed =
                    VirtualPackageParser.parse(record);
            MANIFESTS.put(packageName, parsed);
            return parsed;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 是否虚拟包且清单已缓存。 */
    public static boolean isVirtual(String packageName) {
        return packageName != null && MANIFESTS.containsKey(packageName);
    }

    /** 查询虚拟包的 ActivityInfo；非虚拟或缺失返回 null。 */
    public static ActivityInfo activityInfo(VirtualPackageStore store, String packageName,
            String className) {
        VirtualPackageParser.VirtualManifest manifest = load(store, packageName);
        if (manifest == null || className == null) {
            return null;
        }
        return manifest.activityMap.get(className);
    }

    /** 虚拟包启动 Activity（MAIN/LAUNCHER）；无则返回 null。 */
    public static ActivityInfo launcher(VirtualPackageStore store, String packageName) {
        VirtualPackageParser.VirtualManifest manifest = load(store, packageName);
        if (manifest == null || manifest.launcherClass == null) {
            return null;
        }
        return manifest.activityMap.get(manifest.launcherClass);
    }

    /** 进程退出或目标切换时清空缓存，避免持有过期清单。 */
    public static void clear() {
        MANIFESTS.clear();
    }
}