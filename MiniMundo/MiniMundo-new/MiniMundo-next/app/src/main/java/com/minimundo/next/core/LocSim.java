package com.minimundo.next.core;

import android.location.Location;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * 虚拟定位的容器侧实现。
 *
 * <p>由 {@link ServiceCacheHook.LocationSimHandler} 在 ILocationManager 代理上调用，
 * 运行在 guest（:target）进程。配置直接读宿主私有目录下的 {@code files/sim.conf}
 * （容器进程与宿主同 uid，可直读），格式与 HoxUI/duola 侧保持一致：</p>
 *
 * <pre>
 * on=1
 * lat=39.908722
 * lng=116.397499
 * pkg:com.tencent.mm=1,22.543100,114.057900
 * </pre>
 *
 * <p>定位策略（duola 引擎验证过的两点法）：</p>
 * <ul>
 *   <li>{@code getLastLocation} 直接返回伪造 Location，不穿透系统；</li>
 *   <li>{@code registerLocationListener}/{@code requestLocationUpdates} 不向系统
 *       注册真实监听（否则真实坐标会覆盖伪造值），由本类按请求间隔自己向目标
 *       的 ILocationListener 回调推伪造位置；</li>
 *   <li>{@code getCurrentLocation} 延迟一小段后单次回调伪造位置；</li>
 *   <li>{@code unregisterLocationListener}/{@code removeUpdates} 停止本类的投递。</li>
 * </ul>
 */
public final class LocSim {

    private static final String TAG = "MiniMundo";

    /** sim.conf 候选路径：宿主 files 目录优先，绝对路径兜底。 */
    private static final String[] CANDIDATES = {
            "/data/user/0/com.minimundo.next/files/sim.conf",
            "/data/data/com.minimundo.next/files/sim.conf",
            "/data/user_de/0/com.minimundo.next/files/sim.conf"
    };

    private static final long MIN_INTERVAL_MS = 500L;
    private static final long MAX_INTERVAL_MS = 5000L;
    private static final long DEFAULT_INTERVAL_MS = 1000L;

    private static long sStamp = Long.MIN_VALUE;
    private static boolean sGlobalOn;
    private static double sLat = 39.908722d;
    private static double sLng = 116.397499d;
    private static final Map<String, double[]> sPerPackage = new HashMap<>();

    /** ILocationListener 接口类（hidden，反射解析，解析失败则整个功能降级为空操作）。 */
    private static Class<?> sListenerClass;
    private static Method sOnLocationChanged;
    private static boolean sListenerResolved;

    private static HandlerThread sThread;
    private static Handler sHandler;
    /** listener 对象（身份比较） -> 周期投递任务。 */
    private static final Map<Object, Runnable> sTicks = new HashMap<>();

    private LocSim() {
    }

    /** 当前目标应用是否开启虚拟定位。 */
    public static boolean active() {
        try {
            load();
            String target = com.minimundo.next.clone.CloneConfig.target();
            if (target != null) {
                double[] override = sPerPackage.get(target);
                if (override != null) {
                    return override[0] != 0d;
                }
            }
            return sGlobalOn;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 造一个伪造 Location；未开启时返回 null。 */
    public static Location location() {
        if (!active()) {
            return null;
        }
        double lat = sLat;
        double lng = sLng;
        String target = com.minimundo.next.clone.CloneConfig.target();
        if (target != null) {
            double[] override = sPerPackage.get(target);
            if (override != null && override[0] != 0d) {
                lat = override[1];
                lng = override[2];
            }
        }
        return make(lat, lng);
    }

    /** registerLocationListener / requestLocationUpdates：接管投递，返回是否已接管。 */
    public static boolean register(Object[] args) {
        Object listener = findListener(args);
        if (listener == null) {
            return false;
        }
        startTick(listener, intervalOf(args));
        return true;
    }

    /** getCurrentLocation：延迟 80ms 单次回调。 */
    public static boolean oneShot(Object[] args) {
        final Object listener = findListener(args);
        if (listener == null) {
            return false;
        }
        handler().postDelayed(new Runnable() {
            @Override
            public void run() {
                deliver(listener);
            }
        }, 80L);
        return true;
    }

    /** unregisterLocationListener / removeUpdates：停止本类投递。 */
    public static void unregister(Object[] args) {
        Object listener = findListener(args);
        if (listener != null) {
            stopTick(listener);
        }
    }

    // ---------------------------------------------------------------- 投递

    private static synchronized void startTick(final Object listener, long intervalMs) {
        stopTickLocked(listener);
        final long interval = clamp(intervalMs);
        Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (!active()) {
                    stopTick(listener);
                    return;
                }
                if (!deliver(listener)) {
                    stopTick(listener);
                    return;
                }
                Handler h = sHandler;
                if (h != null) {
                    h.postDelayed(this, interval);
                }
            }
        };
        sTicks.put(listener, tick);
        handler().post(tick);
        Log.i(TAG, "loc sim register interval=" + interval + "ms");
    }

    private static synchronized void stopTick(Object listener) {
        stopTickLocked(listener);
    }

    private static void stopTickLocked(Object listener) {
        Runnable old = sTicks.remove(listener);
        if (old != null && sHandler != null) {
            sHandler.removeCallbacks(old);
            Log.i(TAG, "loc sim unregister");
        }
    }

    /** 向目标 ILocationListener 回调一次伪造位置；返回 false 表示投递失败应停止。 */
    private static boolean deliver(Object listener) {
        try {
            resolveListener();
            if (sOnLocationChanged == null) {
                return false;
            }
            Location fake = location();
            if (fake == null) {
                return false;
            }
            sOnLocationChanged.invoke(listener, fake);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "loc sim deliver failed: " + t);
            return false;
        }
    }

    private static synchronized Handler handler() {
        if (sHandler == null) {
            sThread = new HandlerThread("mm-loc-sim");
            sThread.start();
            sHandler = new Handler(sThread.getLooper());
        }
        return sHandler;
    }

    // ---------------------------------------------------------------- 解析辅助

    /** 从方法参数里找 ILocationListener 实例。 */
    private static Object findListener(Object[] args) {
        if (args == null) {
            return null;
        }
        try {
            resolveListener();
            if (sListenerClass == null) {
                return null;
            }
            for (Object a : args) {
                if (a != null && sListenerClass.isInstance(a)) {
                    return a;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static synchronized void resolveListener() {
        if (sListenerResolved) {
            return;
        }
        sListenerResolved = true;
        try {
            sListenerClass = Class.forName("android.location.ILocationListener");
            sOnLocationChanged = sListenerClass.getMethod("onLocationChanged", Location.class);
        } catch (Throwable t) {
            Log.w(TAG, "loc sim: ILocationListener unavailable", t);
        }
    }

    /** 请求间隔：LocationRequest.getIntervalMillis()（A12+）/ getInterval()（老版）。 */
    private static long intervalOf(Object[] args) {
        if (args == null) {
            return DEFAULT_INTERVAL_MS;
        }
        for (Object a : args) {
            if (a == null) {
                continue;
            }
            String cn = a.getClass().getName();
            if (!cn.endsWith("LocationRequest")) {
                continue;
            }
            for (String name : new String[]{"getIntervalMillis", "getInterval"}) {
                try {
                    Method m = a.getClass().getMethod(name);
                    m.setAccessible(true);
                    Object v = m.invoke(a);
                    if (v instanceof Long && (Long) v > 0L) {
                        return (Long) v;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return DEFAULT_INTERVAL_MS;
    }

    private static long clamp(long v) {
        if (v < MIN_INTERVAL_MS) {
            return MIN_INTERVAL_MS;
        }
        if (v > MAX_INTERVAL_MS) {
            return MAX_INTERVAL_MS;
        }
        return v;
    }

    private static Location make(double lat, double lng) {
        Location loc = new Location("gps");
        loc.setLatitude(lat);
        loc.setLongitude(lng);
        loc.setAccuracy(5f);
        loc.setAltitude(10d);
        loc.setSpeed(0f);
        loc.setBearing(0f);
        loc.setTime(System.currentTimeMillis());
        loc.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        // 保持 isMock()==false：伪造位置不应带 mock 标记，避免目标侧
        // isFromMockProvider 直接识破。
        return loc;
    }

    // ---------------------------------------------------------------- 配置读取

    /** 文件未变化时零解析；变化后整体重读。 */
    private static void load() {
        File f = pickFile();
        if (f == null) {
            if (sStamp != -1L) {
                sStamp = -1L;
                sGlobalOn = false;
                sPerPackage.clear();
            }
            return;
        }
        long stamp = f.lastModified() ^ (f.length() << 20);
        if (stamp == sStamp) {
            return;
        }
        sStamp = stamp;
        boolean globalOn = false;
        double lat = 39.908722d;
        double lng = 116.397499d;
        Map<String, double[]> perPackage = new HashMap<>();
        String text = read(f);
        if (text != null) {
            for (String line : text.split("\n")) {
                line = line.trim();
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = line.substring(0, eq).trim();
                String value = line.substring(eq + 1).trim();
                if ("on".equals(key)) {
                    globalOn = "1".equals(value);
                } else if ("lat".equals(key)) {
                    lat = number(value, lat);
                } else if ("lng".equals(key)) {
                    lng = number(value, lng);
                } else if (key.startsWith("pkg:")) {
                    double[] triple = parseTriple(value);
                    if (triple != null) {
                        perPackage.put(key.substring(4), triple);
                    }
                }
            }
        }
        sGlobalOn = globalOn;
        sLat = lat;
        sLng = lng;
        sPerPackage.clear();
        sPerPackage.putAll(perPackage);
    }

    private static File pickFile() {
        File f = hostFiles();
        if (f != null && f.isFile()) {
            return f;
        }
        for (String p : CANDIDATES) {
            File c = new File(p);
            if (c.isFile()) {
                return c;
            }
        }
        return null;
    }

    private static File hostFiles() {
        try {
            android.content.Context ctx = Engine.context();
            return ctx == null ? null : new File(ctx.getFilesDir(), "sim.conf");
        } catch (Throwable t) {
            return null;
        }
    }

    private static String read(File f) {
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
            return new String(buf, 0, read, "UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** "1,22.54,114.05" -> {1, 22.54, 114.05}；格式不对返回 null。 */
    private static double[] parseTriple(String value) {
        if (value == null) {
            return null;
        }
        String[] parts = value.split(",");
        if (parts.length < 3) {
            return null;
        }
        try {
            return new double[]{
                    "1".equals(parts[0].trim()) ? 1d : 0d,
                    Double.parseDouble(parts[1].trim()),
                    Double.parseDouble(parts[2].trim())
            };
        } catch (Throwable t) {
            return null;
        }
    }

    private static double number(String text, double fallback) {
        try {
            return Double.parseDouble(text.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }
}
