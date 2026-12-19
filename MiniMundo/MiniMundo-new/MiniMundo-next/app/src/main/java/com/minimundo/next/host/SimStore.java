package com.minimundo.next.host;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 虚拟定位配置的宿主侧读写。
 *
 * <p>配置落到 {@code files/sim.conf}，容器进程里的
 * {@code com.minimundo.next.core.LocSim} 按绝对路径直读，两边格式一致。
 * 不走 SharedPreferences：容器进程读到的是 guest 自己的 prefs，拿不到宿主这份。</p>
 */
public final class SimStore {

    public static final String NAME = "sim.conf";

    private SimStore() {
    }

    public static File file(Context ctx) {
        return new File(ctx.getFilesDir(), NAME);
    }

    public static boolean globalOn(Context ctx) {
        return "1".equals(all(ctx).get("on"));
    }

    public static double globalLat(Context ctx) {
        return number(all(ctx).get("lat"), 39.908722d);
    }

    public static double globalLng(Context ctx) {
        return number(all(ctx).get("lng"), 116.397499d);
    }

    public static boolean appOn(Context ctx, String pkg) {
        String v = all(ctx).get("pkg:" + pkg);
        return v != null && v.startsWith("1,");
    }

    public static void saveGlobal(Context ctx, boolean on, double lat, double lng) {
        Map<String, String> map = all(ctx);
        map.put("on", on ? "1" : "0");
        map.put("lat", String.valueOf(lat));
        map.put("lng", String.valueOf(lng));
        write(ctx, map);
    }

    public static void saveApp(Context ctx, String pkg, boolean on, double lat, double lng) {
        Map<String, String> map = all(ctx);
        map.put("pkg:" + pkg, (on ? "1" : "0") + "," + lat + "," + lng);
        write(ctx, map);
    }

    public static void clearApp(Context ctx, String pkg) {
        Map<String, String> map = all(ctx);
        map.remove("pkg:" + pkg);
        write(ctx, map);
    }

    /** 该应用实际生效的纬度：有覆盖用覆盖，否则用全局。 */
    public static double effectiveLat(Context ctx, String pkg) {
        String v = pkg == null ? null : all(ctx).get("pkg:" + pkg);
        return v != null ? number(part(v, 1), globalLat(ctx)) : globalLat(ctx);
    }

    public static double effectiveLng(Context ctx, String pkg) {
        String v = pkg == null ? null : all(ctx).get("pkg:" + pkg);
        return v != null ? number(part(v, 2), globalLng(ctx)) : globalLng(ctx);
    }

    public static Map<String, String> all(Context ctx) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        File f = file(ctx);
        if (!f.isFile()) {
            return map;
        }
        FileInputStream in = null;
        try {
            long len = Math.min(f.length(), 64L * 1024L);
            byte[] buf = new byte[(int) len];
            in = new FileInputStream(f);
            int read = 0;
            while (read < buf.length) {
                int n = in.read(buf, read, buf.length - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            String text = new String(buf, 0, read, "UTF-8");
            for (String line : text.split("\n")) {
                line = line.trim();
                int eq = line.indexOf('=');
                if (eq > 0) {
                    map.put(line.substring(0, eq), line.substring(eq + 1));
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return map;
    }

    private static void write(Context ctx, Map<String, String> map) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : map.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(file(ctx));
            out.write(sb.toString().getBytes("UTF-8"));
            out.flush();
        } catch (Throwable ignored) {
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String part(String value, int index) {
        if (value == null) {
            return null;
        }
        String[] parts = value.split(",");
        return parts.length > index ? parts[index] : null;
    }

    private static double number(String text, double fallback) {
        if (text == null) {
            return fallback;
        }
        try {
            return Double.parseDouble(text.trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }
}
