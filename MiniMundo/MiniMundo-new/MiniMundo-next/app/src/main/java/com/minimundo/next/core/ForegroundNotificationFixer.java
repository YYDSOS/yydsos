package com.minimundo.next.core;

import android.app.Notification;
import android.content.Context;
import android.graphics.drawable.Icon;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * 前台服务通知修正（对齐 Mundo 的 notification 兜底）。
 *
 * <p>AMS 侧 {@code ServiceRecord.signalForegroundServiceNotification} 对
 * {@code startForeground} 送来的通知做两项硬校验，任一不过就
 * {@code killMisbehavingService} 把进程杀掉，客户端只看到
 * {@code CannotPostForegroundServiceNotificationException: Bad notification
 * for startForeground}（com.excelliance 现场）：</p>
 *
 * <ol>
 *   <li>{@code Notification.getChannelId()} 对应的渠道必须存在于
 *       <b>服务记录所属包</b>下（克隆里是宿主包名）——否则 targetSdk≥27 直接抛；</li>
 *   <li>{@code ApplicationInfo.icon} 为空且通知也没有小图标时抛。</li>
 * </ol>
 *
 * <p>克隆环境里两条都容易踩：目标进程里 {@code NotificationManager} 已被换绑到
 * 宿主身份，目标建的渠道落在宿主包下，但<b>渠道可能根本没建</b>（创建调用被
 * Blockade 降级吞掉、或目标只在它自己的"主进程"里建而这里跑的是克隆进程），
 * 于是 {@code startForeground} 必然被杀。这里在调用真正下发前把通知补成 AMS
 * 能接受的形态：渠道缺就补一个宿主包下的低优先级渠道、小图标缺就补系统图标。</p>
 *
 * <p>改的是"能不能显示"而不是业务语义：渠道 id 被替换时会打 W 级日志，便于
 * 分清"目标本来就有渠道只是没生效"和"目标压根没建渠道"。</p>
 */
final class ForegroundNotificationFixer {

    private static final String TAG = "MiniMundo";

    /** 兜底渠道 id：固定值，保证重复调用幂等。 */
    private static final String FALLBACK_CHANNEL = "mm_clone_fgs";

    private static volatile boolean sChannelReady;

    /** 防重入：建渠道本身要走 INotificationManager，可能再次回到代理。 */
    private static final ThreadLocal<Boolean> FIXING = new ThreadLocal<>();

    private ForegroundNotificationFixer() {
    }

    /**
     * 把 {@code startForeground} 的通知修正到 AMS 可接受。
     *
     * @return 原通知（可能已被就地改写）；入参为 null 时原样返回，交给 AMS 自己报错。
     */
    static Notification fix(Context host, Notification n) {
        if (host == null || n == null || Boolean.TRUE.equals(FIXING.get())) {
            return n;
        }
        FIXING.set(Boolean.TRUE);
        try {
            String channel = (String) invokeNoArg(n, "getChannelId");
            if (channel == null || channel.isEmpty() || !channelExists(host, channel)) {
                // 渠道缺失是 AMS 杀进程的主因。换成本进程保证存在的兜底渠道，
                // 通知仍能显示，只是归到"克隆服务"分类下。
                Log.w(TAG, "fgs notification channel missing: " + channel
                        + " -> " + FALLBACK_CHANNEL + " (id=" + safeId(n) + ")");
                invokeOneArg(n, "setChannelId", String.class, FALLBACK_CHANNEL);
            }
            // getSmallIcon/setSmallIcon(Icon) 是 API 23 才有的；A6 上小图标走
            // Notification.icon 字段，AMS 也不会因 Icon 缺失杀人，跳过即可。
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                Object smallIcon = invokeNoArg(n, "getSmallIcon");
                if (smallIcon == null) {
                    Object icon = fallbackIcon(host);
                    if (icon != null) {
                        Log.w(TAG, "fgs notification small icon missing, use fallback");
                        invokeOneArg(n, "setSmallIcon", Icon.class, icon);
                    }
                }
            }
            return n;
        } catch (Throwable t) {
            Log.w(TAG, "fgs notification fix failed", t);
            return n;
        } finally {
            FIXING.remove();
        }
    }

    /**
     * 渠道是否已在<b>宿主包</b>下存在（AMS 用服务记录的包名去查）。
     *
     * <p>A8.0（API 26）之前没有通知渠道概念，AMS 也不做这项校验，直接返回 true。
     * 一律用反射：渠道 API 是 26 才有的，项目 minSdk 21，直接调用在低版本上是
     * NoSuchMethodError。</p>
     */
    private static boolean channelExists(Context host, String channelId) {
        if (android.os.Build.VERSION.SDK_INT < 26) {
            return true;
        }
        try {
            Object nm = host.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return true; // 拿不到服务时不要贸然改渠道
            }
            // 代理层会把包名改写成宿主，这里查到的就是 AMS 将要查的那一份。
            Method get = nm.getClass().getMethod("getNotificationChannel", String.class);
            if (get.invoke(nm, channelId) != null) {
                return true;
            }
            // 不存在则顺手建一个低优先级渠道：后续同一 id 的 startForeground
            // 直接命中，不再反复走修正路径。
            ensureFallbackChannel(nm);
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "channel probe failed: " + channelId, t);
            return true;
        }
    }

    private static void ensureFallbackChannel(Object nm) {
        if (sChannelReady) {
            return;
        }
        try {
            Class<?> chCls = Class.forName("android.app.NotificationChannel");
            Class<?> nmCls = Class.forName("android.app.NotificationManager");
            int importanceLow = nmCls.getField("IMPORTANCE_LOW").getInt(null);
            Object ch = chCls.getConstructor(String.class, CharSequence.class, int.class)
                    .newInstance(FALLBACK_CHANNEL, "Clone service", importanceLow);
            chCls.getMethod("setShowBadge", boolean.class).invoke(ch, false);
            nm.getClass().getMethod("createNotificationChannel", chCls).invoke(nm, ch);
            sChannelReady = true;
            Log.i(TAG, "fallback fgs channel created: " + FALLBACK_CHANNEL);
        } catch (Throwable t) {
            Log.w(TAG, "fallback channel create failed", t);
        }
    }

    /**
     * 兜底小图标：优先系统状态栏图标。
     *
     * <p>不用宿主自己的 launcher 图标——A8.0 之后它多半是 adaptive icon
     * （{@code mipmap-anydpi-v26}），放进小图标位在部分 ROM 上会直接崩在
     * 通知栏渲染里。系统图标一定存在且尺寸正确。</p>
     */
    private static Object fallbackIcon(Context host) {
        try {
            return Icon.createWithResource("android", android.R.drawable.stat_notify_sync);
        } catch (Throwable t) {
            Log.w(TAG, "system fallback icon unavailable", t);
        }
        try {
            int res = host.getApplicationInfo().icon;
            if (res != 0) {
                return Icon.createWithResource(host.getPackageName(), res);
            }
        } catch (Throwable t) {
            Log.w(TAG, "app icon fallback failed", t);
        }
        return null;
    }

    private static Object invokeNoArg(Object target, String name) {
        try {
            Method m = target.getClass().getMethod(name);
            m.setAccessible(true);
            return m.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void invokeOneArg(Object target, String name, Class<?> type, Object arg) {
        try {
            Method m = target.getClass().getMethod(name, type);
            m.setAccessible(true);
            m.invoke(target, arg);
        } catch (Throwable t) {
            Log.w(TAG, name + " failed", t);
        }
    }

    private static String safeId(Notification n) {
        try {
            return String.valueOf(com.minimundo.next.clone.Reflect.get(n, "mId"));
        } catch (Throwable t) {
            return "?";
        }
    }
}
