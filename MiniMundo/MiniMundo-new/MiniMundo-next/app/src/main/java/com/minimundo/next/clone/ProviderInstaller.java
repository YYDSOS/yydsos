package com.minimundo.next.clone;

import android.content.ContentProvider;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 目标 ContentProvider 装载（从 {@link ApkLoader} 拆出）。
 *
 * <p>三条职责：装载前按清单声明预注册 authority（{@link #preRegister}，解决
 * "插件框架在 attachBaseContext 里就查自身 provider" 的鸡生蛋问题）、装载后经
 * {@code ActivityThread.installContentProviders} 装进本进程（{@link #install}）、
 * 把本地实例同步进 {@link ProviderRegistry} 供占坑壳与 AmHook 路由
 * （registerLocalProviders）。</p>
 */
final class ProviderInstaller {

    private static final String TAG = "MiniMundo";

    private ProviderInstaller() {
    }

    /**
     * 装载前按目标清单声明预注册 provider authority（cp 实例暂缺，仅 ProviderInfo）。
     * 让 {@code AmHook.rewriteProviderAuthority} 在 Application.attachBaseContext
     * 阶段就能把目标包自己的 provider 查询引到宿主占坑壳；真实实例回填仍由
     * {@link #install} 完成。
     */
    static void preRegister(Context host, String targetPackage) {
        try {
            VirtualPackageStore store = new VirtualPackageStore(host);
            if (store.isVirtual(targetPackage)) {
                VirtualPackageParser.VirtualManifest manifest =
                        VirtualComponentResolver.load(store, targetPackage);
                if (manifest != null) {
                    for (ProviderInfo p : manifest.providers) {
                        ProviderRegistry.register(p.authority, null, p);
                    }
                    CloneStubProvider.extendAuthorities();
                }
                return;
            }
            PackageInfo pi = host.getPackageManager().getPackageInfo(targetPackage,
                    PackageManager.GET_PROVIDERS | PackageManager.GET_META_DATA);
            if (pi == null || pi.providers == null) {
                return;
            }
            int n = 0;
            for (ProviderInfo p : pi.providers) {
                if (p == null || p.authority == null) {
                    continue;
                }
                ProviderRegistry.register(p.authority, null, p);
                n++;
            }
            Log.i(TAG, "pre-registered provider authorities: " + n);
            // 立刻扩占坑壳 mAuthorities：部分插件框架在 makeApplication
            // （attachBaseContext）里就查自身 provider，早于 installProviders。
            CloneStubProvider.extendAuthorities();
        } catch (Throwable t) {
            Log.w(TAG, "pre-register providers failed", t);
        }
    }

    /** 把目标 app 声明的 ContentProvider 装进宿主进程（跳过其它进程声明的）。 */
    static void install(Context host, ApkLoader.Loaded loaded) {
        if (loaded.application == null) {
            return;
        }
        try {
            // 清单必须在目标代码跑起来之前取。目标框架（Mira 等）会在
            // makeApplication 里接管 PackageManager 代理，之后
            // getPackageInfo(GET_PROVIDERS) 返回的 providers 会变成空/null，
            // 于是 provider 一个都装不进来：目标自查自身 authority 时落到占坑壳，
            // 占坑壳又实例化不出真实 provider，调用返回 null 后目标每 200ms 重试，
            // 装载永远停在 loading。preRegister 已经抓过一份，这里直接用。
            List<ProviderInfo> declared = new ArrayList<>(ProviderRegistry.infos());
            if (declared.isEmpty()) {
                PackageInfo pi = host.getPackageManager().getPackageInfo(
                        loaded.targetPackage, PackageManager.GET_PROVIDERS | PackageManager.GET_META_DATA);
                if (pi != null && pi.providers != null) {
                    java.util.Collections.addAll(declared, pi.providers);
                }
            }
            if (declared.isEmpty()) {
                Log.w(TAG, "no provider declarations for " + loaded.targetPackage);
                return;
            }
            String proc = ActivityThreadCompat.processName();
            List<ProviderInfo> list = new ArrayList<>();
            // 多 authority 的 provider 在 INFOS 里按 authority 各存一份（同一对象），
            // installContentProviders 会按 ProviderInfo.authority 自行拆分，
            // 重复对象会导致同一 authority 被装两遍，这里按对象身份去重。
            java.util.IdentityHashMap<ProviderInfo, Boolean> seen = new java.util.IdentityHashMap<>();
            int skipped = 0;
            for (ProviderInfo p : declared) {
                if (p == null || p.authority == null) {
                    continue;
                }
                if (p.packageName != null && !p.packageName.equals(loaded.targetPackage)) {
                    continue; // 上一个目标残留的登记
                }
                if (seen.containsKey(p)) {
                    continue;
                }
                seen.put(p, Boolean.TRUE);
                if (hasLocalInstance(p)) {
                    // makeApplication 期间占坑壳已按需实例化过（目标自查自身
                    // provider），再装一遍会跑第二遍 onCreate，把目标自己的
                    // 单例/锁状态打乱。
                    skipped++;
                    continue;
                }
                String pn = p.processName;
                if (pn != null && !pn.equals(loaded.targetPackage) && !pn.equals(proc)) {
                    continue; // 其它进程的 provider，交回系统按需拉起
                }
                list.add(p);
            }
            if (list.isEmpty()) {
                return;
            }
            Object thread = ActivityThreadCompat.current();
            if (thread == null) {
                Log.w(TAG, "installContentProviders skipped: no ActivityThread");
                return;
            }
            Method m = Class.forName("android.app.ActivityThread")
                    .getDeclaredMethod("installContentProviders", Context.class, List.class);
            m.setAccessible(true);
            m.invoke(thread, loaded.application, list);
            Log.i(TAG, "installed target content providers: " + list.size()
                    + " (already created: " + skipped + ")");
            registerLocalProviders(thread, list);
        } catch (Throwable t) {
            Log.w(TAG, "installContentProviders failed", t);
        }
    }

    /** 该 provider 的任一 authority 是否已有按需实例化的实例。 */
    private static boolean hasLocalInstance(ProviderInfo p) {
        if (p.authority == null) {
            return false;
        }
        for (String a : p.authority.split(";")) {
            String key = a != null ? a.trim() : null;
            if (key != null && !key.isEmpty() && ProviderRegistry.get(key) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把刚装进 {@code ActivityThread.mProviderMap} 的本地 provider 同步登记到
     * {@link ProviderRegistry}——占坑壳 {@link CloneStubProvider} 与 {@code AmHook}
     * 的 authority 重写都依赖这份表。字段名跨代略有差异，取不到就跳过不报错
     * （Mundo blockade 兜底哲学）。
     *
     * <p>mProviderMap 里同时有宿主自己的 provider（BootstrapProvider 等）。不按
     * 目标声明过滤就会把它们登记成"目标 provider"：AmHook 会把宿主 authority
     * 也改写成占坑壳、占坑壳的 mAuthorities 也会扩进宿主 authority，形成自我
     * 转发与 authority 冲突。</p>
     */
    private static void registerLocalProviders(Object thread, List<ProviderInfo> declared) {
        try {
            Object mapObj = Reflect.get(thread, "mProviderMap");
            if (!(mapObj instanceof java.util.Map)) {
                return;
            }
            java.util.Set<String> allowed = new java.util.HashSet<>();
            for (ProviderInfo p : declared) {
                if (p == null || p.authority == null) {
                    continue;
                }
                for (String a : p.authority.split(";")) {
                    String key = a != null ? a.trim() : null;
                    if (key != null && !key.isEmpty()) {
                        allowed.add(key);
                    }
                }
            }
            if (allowed.isEmpty()) {
                return;
            }
            int n = 0;
            for (Object entryObj : ((java.util.Map<?, ?>) mapObj).entrySet()) {
                java.util.Map.Entry<?, ?> e = (java.util.Map.Entry<?, ?>) entryObj;
                String auth = (String) Reflect.get(e.getKey(), "authority");
                if (auth == null || !allowed.contains(auth)) {
                    continue;
                }
                Object record = e.getValue();
                ContentProvider cp = (ContentProvider) Reflect.get(record, "mLocalProvider");
                if (cp == null) {
                    continue;
                }
                ProviderRegistry.register(auth, cp, null);
                n++;
            }
            Log.i(TAG, "registered local providers: " + n);
            // 占坑壳装机时 mAuthorities 只有宿主 stubN——把目标 authority 并进去，
            // 客户端带原始 authority 的 uri 才能过 validateIncomingAuthority。
            CloneStubProvider.extendAuthorities();
        } catch (Throwable t) {
            Log.w(TAG, "register local providers failed", t);
        }
    }

}
