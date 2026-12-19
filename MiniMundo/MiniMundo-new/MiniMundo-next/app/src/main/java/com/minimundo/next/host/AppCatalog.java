package com.minimundo.next.host;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 已安装应用目录：一次扫描、进程内缓存，主界面与「添加应用」共用。
 *
 * <p>旧实现每打开一次页面就 {@code getInstalledApplications(GET_META_DATA)}
 * 再逐包 {@code getLaunchIntentForPackage}（每包一次 queryIntentActivities
 * 跨进程）再逐包 {@code loadIcon}（每个 APK 打开一次资源表）。80 个应用
 * 就是 160 次 PMS IPC 加 80 次资源解析，全部串在后台线程上，页面要等好几秒。</p>
 *
 * <p>现在：启动器入口集合用一次 queryIntentActivities 拿全，标签在后台解，
 * 图标按行懒加载并回填缓存，同一份列表在 2 分钟内不再重扫。</p>
 */
public final class AppCatalog {

    private static final String TAG = "MiniMundoNext";
    private static final long TTL_MS = 120_000L;

    /** 一条已安装且带启动入口的应用记录。 */
    public static final class Entry {
        public final String pkg;
        public volatile String label;
        public volatile Drawable icon;

        Entry(String pkg, String label) {
            this.pkg = pkg;
            this.label = label;
        }
    }

    public interface Listener {
        void onLoaded(List<Entry> entries);
    }

    public interface IconListener {
        void onIcon(Drawable icon);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile List<Entry> sEntries;
    private static volatile long sStamp;
    private static final Object SCAN_LOCK = new Object();
    private static final List<Listener> WAITERS = new ArrayList<>();
    private static volatile boolean sScanning;

    private static final Object ICON_LOCK = new Object();
    private static final Map<String, List<IconListener>> ICON_WAITERS = new HashMap<>();
    private static final Set<String> ICON_PENDING = new HashSet<>();
    private static ExecutorService sIconPool;

    private AppCatalog() {
    }

    /** 缓存里的目录（可能为 null）。 */
    public static List<Entry> cached() {
        List<Entry> e = sEntries;
        return e != null && System.currentTimeMillis() - sStamp < TTL_MS ? e : null;
    }

    /** 丢弃缓存（安装/卸载后调用）。 */
    public static void invalidate() {
        sEntries = null;
        sStamp = 0L;
    }

    /**
     * 取应用目录：命中缓存时同步回调（仍在主线程，调用方此时还没渲染过任何行，
     * 不会造成额外 jank），否则后台扫描后回主线程回调。
     */
    public static void load(Context ctx, Listener listener) {
        if (ctx == null || listener == null) {
            return;
        }
        List<Entry> hit = cached();
        if (hit != null) {
            final List<Entry> list = hit;
            MAIN.post(() -> listener.onLoaded(list));
            return;
        }
        final Context app = ctx.getApplicationContext();
        synchronized (SCAN_LOCK) {
            WAITERS.add(listener);
            if (sScanning) {
                return;
            }
            sScanning = true;
        }
        Thread t = new Thread(() -> {
            List<Entry> scanned = scan(app);
            List<Listener> waiters;
            synchronized (SCAN_LOCK) {
                sEntries = scanned;
                sStamp = System.currentTimeMillis();
                sScanning = false;
                waiters = new ArrayList<>(WAITERS);
                WAITERS.clear();
            }
            MAIN.post(() -> {
                for (Listener l : waiters) {
                    try {
                        l.onLoaded(scanned);
                    } catch (Throwable tt) {
                        Log.w(TAG, "app catalog listener failed", tt);
                    }
                }
            });
        }, "mm-app-catalog");
        t.setDaemon(true);
        t.start();
    }

    /** 后台解标签与入口判定；图标留到渲染时懒加载。 */
    private static List<Entry> scan(Context ctx) {
        List<Entry> out = new ArrayList<>();
        try {
            PackageManager pm = ctx.getPackageManager();
            Set<String> launchable = launchablePackages(pm);
            List<ApplicationInfo> apps = pm.getInstalledApplications(0);
            String host = ctx.getPackageName();
            for (ApplicationInfo ai : apps) {
                if (ai == null
                        || (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                        || host.equals(ai.packageName)
                        || !launchable.contains(ai.packageName)) {
                    continue;
                }
                String label;
                try {
                    CharSequence cs = ai.loadLabel(pm);
                    label = cs != null ? cs.toString() : ai.packageName;
                } catch (Throwable ignored) {
                    label = ai.packageName;
                }
                out.add(new Entry(ai.packageName, label));
            }
            Collections.sort(out, new Comparator<Entry>() {
                @Override
                public int compare(Entry a, Entry b) {
                    return a.label.compareToIgnoreCase(b.label);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "app catalog scan failed", t);
        }
        return out;
    }

    /** 一次 IPC 拿全部启动器入口，替代逐包 getLaunchIntentForPackage。 */
    private static Set<String> launchablePackages(PackageManager pm) {
        Set<String> set = new HashSet<>();
        collectLauncherTargets(pm, Intent.ACTION_MAIN, Intent.CATEGORY_LAUNCHER, set);
        if (Build.VERSION.SDK_INT >= 21) {
            collectLauncherTargets(pm, Intent.ACTION_MAIN,
                    Intent.CATEGORY_LEANBACK_LAUNCHER, set);
        }
        return set;
    }

    private static void collectLauncherTargets(PackageManager pm, String action,
            String category, Set<String> out) {
        try {
            Intent intent = new Intent(action).addCategory(category);
            List<ResolveInfo> list = pm.queryIntentActivities(intent, 0);
            if (list == null) {
                return;
            }
            for (ResolveInfo ri : list) {
                if (ri != null && ri.activityInfo != null) {
                    out.add(ri.activityInfo.packageName);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "app catalog query failed: " + category, t);
        }
    }

    /** 图标懒加载：命中缓存立即回主线程回调，否则后台解一个再回填。 */
    public static void loadIcon(Context ctx, Entry e, IconListener listener) {
        if (e == null) {
            return;
        }
        Drawable cachedIcon = e.icon;
        if (cachedIcon != null) {
            if (listener != null) {
                listener.onIcon(cachedIcon);
            }
            return;
        }
        if (ctx == null) {
            return;
        }
        final Context app = ctx.getApplicationContext();
        boolean submit = false;
        synchronized (ICON_LOCK) {
            if (listener != null) {
                List<IconListener> ls = ICON_WAITERS.get(e.pkg);
                if (ls == null) {
                    ls = new ArrayList<>(2);
                    ICON_WAITERS.put(e.pkg, ls);
                }
                ls.add(listener);
            }
            if (!ICON_PENDING.contains(e.pkg)) {
                ICON_PENDING.add(e.pkg);
                submit = true;
            }
        }
        if (!submit) {
            return;
        }
        iconPool().execute(() -> {
            Drawable icon = null;
            try {
                icon = app.getPackageManager().getApplicationIcon(e.pkg);
            } catch (Throwable ignored) {
            }
            e.icon = icon;
            List<IconListener> ls;
            synchronized (ICON_LOCK) {
                ICON_PENDING.remove(e.pkg);
                ls = ICON_WAITERS.remove(e.pkg);
            }
            if (ls == null || ls.isEmpty()) {
                return;
            }
            final Drawable got = icon;
            MAIN.post(() -> {
                for (IconListener l : ls) {
                    try {
                        l.onIcon(got);
                    } catch (Throwable ignored) {
                    }
                }
            });
        });
    }

    private static synchronized ExecutorService iconPool() {
        if (sIconPool == null) {
            sIconPool = Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "mm-app-icon");
                t.setDaemon(true);
                return t;
            });
        }
        return sIconPool;
    }
}
