package com.minimundo.next.clone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.util.Log;

import java.util.List;
import java.util.Set;

/**
 * 目标静态 receiver 转动态注册（对齐 Mundo z31 广播分发语义）。
 *
 * <p>问题：AMS 按 manifest 把广播派发给目标包的真进程（真包真实安装在设备
 * 上），本克隆进程（宿主 uid）不在 AMS 的静态 receiver 派发表里——目标 app
 * 声明的静态 receiver 永远收不到广播。</p>
 *
 * <p>解法：装载时读目标 manifest 的 receiver 声明（真 PMS 数据，含
 * IntentFilter），把声明匹配当前进程身份的 receiver 实例化并动态注册到
 * 宿主上下文。广播到达时框架直接回调目标 receiver 实例：extras 解析走
 * 合并 classloader；PendingResult 由框架 dispatcher 天然管理（直注册模型
 * 无需伪造 receiver 实例）。副作用：真包也会收到同一广播（AMS 双派发），
 * 真包未被克隆时本就如此，可以接受。</p>
 *
 * <p>进程归属过滤：manifest 里 {@code android:process} 声明的 receiver
 * （如 {@code :push}）只在对应坑位进程注册，主进程只注册默认进程的
 * receiver——对齐真包多进程派发语义，避免 push 坑位进程收到主进程广播。</p>
 */
public final class ReceiverProxy {
    private static final String TAG = "MiniMundo";

    /** 已注册项（类名 + filter 指纹）。同一 receiver 可声明多个 filter。 */
    private static final Set<String> INSTALLED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private ReceiverProxy() {
    }

    /**
     * @param identity 当前进程应承担的目标进程身份（主进程 = 目标包名；
     *                 坑位进程 = 目标 manifest 的 process 全名）
     */
    public static void installReceivers(Context host, String targetPackage,
                                         ClassLoader cl, String identity) {
        VirtualPackageStore store = new VirtualPackageStore(host);
        VirtualPackageParser.VirtualManifest virtual = VirtualComponentResolver.load(store, targetPackage);
        if (virtual != null) {
            installVirtualReceivers(host, targetPackage, cl, identity, virtual);
            return;
        }
        try {
            PackageManager pm = host.getPackageManager();
            Intent probe = new Intent().setPackage(targetPackage);
            List<ResolveInfo> ris = pm.queryBroadcastReceivers(probe,
                    PackageManager.GET_META_DATA);
            if (ris == null || ris.isEmpty()) {
                Log.i(TAG, "no static receivers for " + targetPackage);
                return;
            }
            int n = 0;
            for (ResolveInfo ri : ris) {
                try {
                    if (ri == null || ri.activityInfo == null || ri.filter == null) {
                        continue;
                    }
                    String cls = ri.activityInfo.name;
                    if (cls == null) {
                        continue;
                    }
                    // 进程归属：默认主进程；:suffix -> target+suffix；全名直比
                    String proc = ri.activityInfo.processName;
                    String want = proc == null ? targetPackage
                            : (proc.startsWith(":") ? targetPackage + proc : proc);
                    if (!want.equals(identity)) {
                        continue;
                    }
                    // 幂等键必须含 filter：同一 receiver 声明多个 intent-filter 时，
                    // PMS 会为每个 filter 返回一条 ResolveInfo，仅按类名去重会漏注册
                    // 第 2..N 个 filter（如同时收 BOOT_COMPLETED 与自定义 action）。
                    String key = identity + "#" + cls + "#" + filterKey(ri.filter);
                    if (!INSTALLED.add(key)) {
                        continue;
                    }
                    try {
                        BroadcastReceiver receiver = (BroadcastReceiver)
                                cl.loadClass(cls).newInstance();
                        if (android.os.Build.VERSION.SDK_INT >= 33) {
                            // targetSdk 33+：动态注册必须显式可见性标志。按 manifest
                            // 的 exported 语义选择，避免给非导出 receiver 放行外部广播。
                            int flags = ri.activityInfo.exported
                                    ? android.content.Context.RECEIVER_EXPORTED
                                    : android.content.Context.RECEIVER_NOT_EXPORTED;
                            host.registerReceiver(receiver, ri.filter,
                                    ri.activityInfo.permission, null, flags);
                        } else {
                            host.registerReceiver(receiver, ri.filter,
                                    ri.activityInfo.permission, null);
                        }
                        n++;
                    } catch (Throwable t) {
                        // 注册失败：撤销幂等标记，下次装载可重试。
                        INSTALLED.remove(key);
                        Log.w(TAG, "static receiver register failed: " + cls, t);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "static receiver register failed: "
                            + (ri != null && ri.activityInfo != null
                            ? ri.activityInfo.name : "?"), t);
                }
            }
            Log.i(TAG, "static receivers dynamic-proxy registered: " + n
                    + " (identity=" + identity + ")");
        } catch (Throwable t) {
            Log.w(TAG, "install receivers failed", t);
        }
    }

    private static void installVirtualReceivers(Context host, String targetPackage,
            ClassLoader cl, String identity, VirtualPackageParser.VirtualManifest manifest) {
        int count = 0;
        for (android.content.pm.ActivityInfo info : manifest.receivers) {
            String process = info.processName == null ? targetPackage
                    : info.processName.startsWith(":") ? targetPackage + info.processName
                    : info.processName;
            if (!identity.equals(process)) continue;
            java.util.List<IntentFilter> filters = manifest.receiverFilters.get(info.name);
            if (filters == null) continue;
            for (IntentFilter filter : filters) {
                if (register(host, cl, identity, info, filter)) count++;
            }
        }
        Log.i(TAG, "virtual static receivers registered: " + count + " (identity=" + identity + ")");
    }

    private static boolean register(Context host, ClassLoader cl, String identity,
            android.content.pm.ActivityInfo info, IntentFilter filter) {
        String key = identity + "#" + info.name + "#" + filterKey(filter);
        if (!INSTALLED.add(key)) return false;
        try {
            BroadcastReceiver receiver = (BroadcastReceiver) cl.loadClass(info.name).newInstance();
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                host.registerReceiver(receiver, filter, info.permission, null,
                        info.exported ? Context.RECEIVER_EXPORTED : Context.RECEIVER_NOT_EXPORTED);
            } else {
                host.registerReceiver(receiver, filter, info.permission, null);
            }
            return true;
        } catch (Throwable t) {
            INSTALLED.remove(key);
            Log.w(TAG, "virtual receiver register failed: " + info.name, t);
            return false;
        }
    }

    /** IntentFilter 的稳定指纹（动作/类别/类型/scheme/authority/path）。 */
    private static String filterKey(IntentFilter f) {
        StringBuilder b = new StringBuilder();
        appendIter(b, f.actionsIterator());
        appendIter(b, f.categoriesIterator());
        appendIter(b, f.typesIterator());
        appendIter(b, f.schemesIterator());
        // AuthorityEntry/PatternMatcher 未实现 toString（Object.toString 带实例
        // 哈希，跨次查询不稳定），必须取语义字段拼指纹。
        java.util.Iterator<IntentFilter.AuthorityEntry> ai = f.authoritiesIterator();
        while (ai != null && ai.hasNext()) {
            IntentFilter.AuthorityEntry a = ai.next();
            b.append(a.getHost()).append(':').append(a.getPort()).append('|');
        }
        b.append('/');
        java.util.Iterator<android.os.PatternMatcher> pi = f.pathsIterator();
        while (pi != null && pi.hasNext()) {
            android.os.PatternMatcher p = pi.next();
            b.append(p.getPath()).append(':').append(p.getType()).append('|');
        }
        b.append('/');
        return b.toString();
    }

    private static void appendIter(StringBuilder b, java.util.Iterator<?> it) {
        while (it != null && it.hasNext()) {
            b.append(it.next()).append('|');
        }
        b.append('/');
    }
}
