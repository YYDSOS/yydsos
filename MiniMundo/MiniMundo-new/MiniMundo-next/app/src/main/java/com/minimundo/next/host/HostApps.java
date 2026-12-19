package com.minimundo.next.host;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 宿主侧「已添加应用」列表持久化（宿主首页的多开收藏）。
 *
 * <p>引擎层仍是单目标克隆：同一时刻只有一个目标在跑，列表只是 UI 收藏。
 * 点击某项「启动」时会先把它 {@code setTarget} 再拉起，因此列表里可以有
 * 任意多个应用。</p>
 */
public final class HostApps {

    private static final String PREFS = "mm_host";
    private static final String KEY_ADDED = "added_packages";

    private HostApps() {
    }

    /** 已添加应用包名列表（保持插入顺序）。 */
    public static List<String> added(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        List<String> list = new ArrayList<>(prefs.getStringSet(KEY_ADDED,
                Collections.<String>emptySet()));
        Collections.sort(list);
        return list;
    }

    public static boolean contains(Context ctx, String pkg) {
        return added(ctx).contains(pkg);
    }

    /** 加入已添加列表（幂等），返回是否新增。 */
    public static boolean add(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        java.util.Set<String> set = new java.util.LinkedHashSet<>(
                prefs.getStringSet(KEY_ADDED, Collections.<String>emptySet()));
        boolean changed = set.add(pkg);
        if (changed) {
            prefs.edit().putStringSet(KEY_ADDED, set).commit();
        }
        return changed;
    }

    /** 从已添加列表移除，返回是否真的移除了一项。 */
    public static boolean remove(Context ctx, String pkg) {
        if (pkg == null) {
            return false;
        }
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        java.util.Set<String> set = new java.util.LinkedHashSet<>(
                prefs.getStringSet(KEY_ADDED, Collections.<String>emptySet()));
        boolean changed = set.remove(pkg);
        if (changed) {
            prefs.edit().putStringSet(KEY_ADDED, set).commit();
        }
        return changed;
    }
}
