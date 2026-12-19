package com.minimundo.next.clone;

import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.os.Handler;
import android.os.Message;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Field;
import java.util.List;

/**
 * 事务层"换记录"：把占坑 Activity 的启动事务，在抵达 ActivityThread 之前换成目标。
 *
 * <p>Activity 启动在 Android 9+ 走 ClientTransaction：AMS 把
 * {@code LaunchActivityItem} 塞进事务，由 ActivityThread.H 处理
 * EXECUTE_TRANSACTION（what=159）消息时执行。每一步都先经 AMS 校验清单条目——所以
 * 请求必须带着占坑壳过去；等消息到达本进程、要真正建 Activity 时，我们在 H 上截住，
 * 把 Item 里的 {@code mIntent}/{@code mInfo} 换成目标组件与目标的 ActivityInfo。此后
 * ActivityThread 会照着目标的 ApplicationInfo 取 LoadedApk、Resources、theme，仿佛
 * 它本来就是目标。</p>
 *
 * <p>Solo 的 LaunchActivityBridge 还兼容 Android 8.1 及以下的 H.LAUNCH_ACTIVITY
 * 分支；MiniMundo 最低 API 24，但只实现 9+ 的 EXECUTE_TRANSACTION 路径，8.x 走
 * {@link CloneInstrumentation} 的兜底实例化。</p>
 */
public final class LaunchActivityBridge {

    private static final String TAG = "MiniMundo";

    private static final String LAUNCH_ITEM =
            "android.app.servertransaction.LaunchActivityItem";

    /**
     * singleTop/singleTask 命中已有实例时，AMS 下发的是 NewIntentItem，
     * 里面仍是重定向后的占坑 Intent。只换 LaunchActivityItem 会让目标
     * Activity 的 onNewIntent 收到 CloneStubActivity，进而按壳类解析参数。
     */
    private static final String NEW_INTENT_ITEM =
            "android.app.servertransaction.NewIntentItem";

    /** ClientTransaction 的类名；以内容判定，免依赖隐藏常量 EXECUTE_TRANSACTION。 */
    private static final String CLIENT_TX =
            "android.app.servertransaction.ClientTransaction";

    /** 销毁事务。mReason 会说明发起方（app request / internal），排黑屏必看。 */
    private static final String DESTROY_ITEM =
            "android.app.servertransaction.DestroyActivityItem";

    /** 同一目标组件的换绑计数窗口；窗口内超过上限判定为自退出循环。 */
    private static final long THROTTLE_WINDOW_MS = 15_000;
    private static final int THROTTLE_LIMIT = 3;

    private final int executeTransactionId;
    private boolean installed;
    /**
     * 安装前 mH 上已有的 Callback。ROM/加固壳可能自己挂一个（如异常兜底、
     * 帧调度），直接覆盖会把它们摘掉；这里保存并在处理完后转发。
     */
    private Handler.Callback previousCallback;
    /** 本进程是否已做过一次换绑计数（循环守护只在进程首次换绑时记账）。 */
    private boolean throttleCounted;
    public LaunchActivityBridge(int executeTransactionId) {
        this.executeTransactionId = executeTransactionId;
    }

    /** 反射读取 ActivityThread.H 的 EXECUTE_TRANSACTION 常量（无则返回 -1）。 */
    public static int resolveExecuteTransactionId() {
        try {
            Class<?> h = Class.forName("android.app.ActivityThread$H");
            Field f = h.getDeclaredField("EXECUTE_TRANSACTION");
            f.setAccessible(true);
            return f.getInt(null);
        } catch (Throwable t) {
            Log.w(TAG, "EXECUTE_TRANSACTION not found", t);
            return -1;
        }
    }

    /** 在 ActivityThread.mH 上挂 Handler.Callback。 */
    public void install() {
        if (installed) {
            return;
        }
        try {
            Object thread = ActivityThreadCompat.current();
            Object h = Reflect.get(thread, "mH");
            if (!(h instanceof Handler)) {
                Log.w(TAG, "mH unavailable");
                return;
            }
            Handler handler = (Handler) h;
            // 取旧 Callback 失败不应阻断安装：链式转发只是附加兼容，装不上照旧覆盖。
            try {
                Object old = Reflect.get(handler, "mCallback");
                previousCallback = old instanceof Handler.Callback ? (Handler.Callback) old : null;
            } catch (Throwable t) {
                previousCallback = null;
                Log.v(TAG, "mCallback read failed", t);
            }
            Reflect.set(handler, "mCallback", (Handler.Callback) this::onMessage);
            installed = true;
            Log.i(TAG, "launch bridge installed (what=" + executeTransactionId
                    + ", chained=" + (previousCallback != null) + ")");
        } catch (Throwable t) {
            Log.w(TAG, "launch bridge install failed", t);
        }
    }

    private boolean onMessage(Message msg) {
        try {
            inspect(msg);
        } catch (Throwable t) {
            Log.w(TAG, "bridge inspect failed", t);
        }
        // 先换绑再转发：已有 Callback 若把消息消费掉，H 就不再派发，
        // 换绑必须先于它执行；返回值仍以已有 Callback 为准。
        Handler.Callback prev = previousCallback;
        return prev != null && prev.handleMessage(msg);
    }

    private void inspect(Message msg) {
        // 不按 msg.what 过滤：that 常量是 hidden field，读取本身可能因未豁免而失败。
        // 改为看 msg.obj 类型：
        //  - ClientTransaction → LaunchActivityItem 换记录（activity 启动）；
        //  - ActivityThread$CreateServiceData → applicationInfo 换目标（service 创建）。
        Object tx = msg.obj;
        if (tx == null) {
            return; // 放行给 H 自己的处理
        }
        String cls = tx.getClass().getName();
        if ("android.app.ActivityThread$CreateServiceData".equals(cls)) {
            try {
                swapService(tx);
            } catch (Throwable t) {
                Log.w(TAG, "service swap failed", t);
            }
            return;
        }
        if (!CLIENT_TX.equals(cls)) {
            return;
        }
        if (CloneRuntime.loaded() != null) {
            traceTransaction(tx);
        }
        try {
            swap(tx);
        } catch (Throwable t) {
            Log.w(TAG, "swap failed", t);
        }
    }

    /**
     * 生命周期事务轨迹（诊断用）。
     *
     * <p>目标 Activity "建好即被销毁 / 只建不画" 时，光看客户端 lifecycle 回调
     * 分不清是谁发起销毁。这里把每次事务的 callback 项与 lifecycle 请求打成一行，
     * DestroyActivityItem 额外带 {@code mReason}（"app request" 表示目标自己
     * finish，"internal" 表示系统侧清理），配合 onResume/onDestroy 日志即可定位。</p>
     */
    private void traceTransaction(Object tx) {
        try {
            StringBuilder sb = new StringBuilder();
            Object callbacks = Reflect.get(tx, "mActivityCallbacks");
            if (callbacks instanceof List) {
                for (Object item : (List<?>) callbacks) {
                    if (item == null) {
                        continue;
                    }
                    if (sb.length() > 0) {
                        sb.append(',');
                    }
                    sb.append(describeItem(item));
                }
            }
            Object req = Reflect.get(tx, "mLifecycleStateRequest");
            Log.v(TAG, "tx callbacks=[" + sb + "] lifecycle="
                    + (req == null ? "null" : describeItem(req)));
        } catch (Throwable ignored) {
        }
    }

    private static String describeItem(Object item) {
        String name = item.getClass().getName();
        int dot = name.lastIndexOf('.');
        String simple = dot >= 0 ? name.substring(dot + 1) : name;
        if (!DESTROY_ITEM.equals(name)) {
            return simple;
        }
        return simple + "(reason=" + Reflect.get(item, "mReason")
                + ",finished=" + Reflect.get(item, "mFinished") + ")";
    }

    /**
     * service 创建兜底换绑：AMS 下发的 CreateServiceData 里 {@code info.applicationInfo}
     * 是 AMS 侧登记的应用（stub service 意图绕过 IActivityManager 代理时可能
     * 按错误归属解析），ActivityThread 按 packageName 查 LoadedApk 会命中宿主条目，
     * 用宿主 classloader 找目标类直接 CNFE。
     *
     * <p>处理：目标 classloader 能加载该类名时，把 applicationInfo 换成目标装载时的
     * ApplicationInfo——{@code getPackageInfoNoCheck} 按 packageName 命中 createPackageContext
     * 注册的目标 LoadedApk（目标 classloader），实例化即成功；AMS 侧 ServiceRecord
     * 与 token 保持原样，后续生命周期照常下发。</p>
     */
    private void swapService(Object data) {
        Object info = Reflect.get(data, "info");
        if (info == null) {
            return;
        }
        String name = (String) Reflect.get(info, "name");
        if (name == null) {
            return;
        }
        ApkLoader.Loaded loaded = CloneRuntime.loaded();
        if (loaded == null) {
            return;
        }
        try {
            loaded.classLoader.loadClass(name);
        } catch (Throwable t) {
            return; // 目标 dex 也没有：宿主自身 service，走原路径
        }
        Object ai = Reflect.get(loaded.loadedApk, "mApplicationInfo");
        if (ai == null) {
            return;
        }
        Reflect.set(info, "applicationInfo", ai);
        Log.i(TAG, "service create swapped to target loadedApk: " + name);
    }

    private void swap(Object tx) {
        if (tx == null) {
            return;
        }
        Object callbacks = Reflect.get(tx, "mActivityCallbacks");
        if (!(callbacks instanceof List)) {
            return;
        }
        for (Object item : (List<?>) callbacks) {
            if (item == null) {
                continue;
            }
            String itemClass = item.getClass().getName();
            if (NEW_INTENT_ITEM.equals(itemClass)) {
                swapNewIntent(item);
                continue;
            }
            if (!LAUNCH_ITEM.equals(itemClass)) {
                continue;
            }
            Intent stub = (Intent) Reflect.get(item, "mIntent");
            if (stub == null || !IntentRedirector.isStubIntent(stub)) {
                // 非壳 launch（宿主自身组件 / 系统语义）放行走原路径。
                // isStubIntent 不命中却长着壳组件名的情形值得留痕：
                // 事务桥静默跳过会让目标以 stub 主题跑起来，难排查。
                if (stub != null && stub.getComponent() != null) {
                    Log.i(TAG, "launch item not stub, skip: "
                            + stub.getComponent().flattenToShortString());
                }
                continue;
            }
            // 目标装载放在首个 launch 事务（此时 handleBindApplication 已完成、
            // 进程状态正常），而非 provider 阶段（bind 中途）——加固包在 bind
            // 中途做解密环境校验会失败（JNI_ERR）。装载保持主线程同步执行，
            // 原因详见 CloneRuntime.ensureLoaded 注释。
            ApkLoader.Loaded loaded = CloneRuntime.ensureLoaded();
            if (loaded == null) {
                Log.w(TAG, "swap skipped: load failed");
                dropLaunchState(item);
                continue;
            }
            Intent real = IntentRedirector.extractRealIntent(stub);
            if (real == stub || real == null || real.getComponent() == null) {
                // 裸 stub（autoLaunch 直发）：用装载时解析出的 launcher。
                real = loaded.launcherIntent;
            }
            if (real == null || real.getComponent() == null) {
                Log.w(TAG, "swap skipped: no real intent, stub=" + stub);
                dropLaunchState(item);
                continue;
            }
            // 目标切换后的残留启动：real 指向旧目标，换绑只会 CNFE。标记后
            // 放行走壳自身（失败页说明原因），当前目标的语义保持干净。
            String realPkg = real.getComponent().getPackageName();
            if (!loaded.targetPackage.equals(realPkg)) {
                Log.w(TAG, "stale launch (loaded=" + loaded.targetPackage + "): " + realPkg);
                stub.putExtra(IntentRedirector.EXTRA_LAUNCH_STALE, true);
                dropLaunchState(item);
                continue;
            }
            // 目标"启动即自行退出"的循环守护：同一组件在连续多个进程里
            // "换绑后立刻退出"（进程退出后 AMS 重建进程重投 launch，每个
            // 循环进程恰有一次换绑）时停止换绑，交给壳显示失败页，避免
            // 无限重启消耗资源。只对进程内首次换绑计数——同一进程里目标
            // 自身的重复导航/通知启动不计，防误伤。
            if (!throttleCounted) {
                throttleCounted = true;
                if (!recordSwapAndCheckThrottle(loaded, real.getComponent().getClassName())) {
                    Log.w(TAG, "launch throttled (target self-exit loop): "
                            + real.getComponent().getClassName());
                    stub.putExtra(IntentRedirector.EXTRA_LAUNCH_THROTTLED, true);
                    dropLaunchState(item);
                    continue;
                }
            }
            try {
                ActivityInfo info = loaded.activityInfo(real.getComponent().getClassName());
                if (info == null) {
                    Log.w(TAG, "swap skipped: no activityInfo for "
                            + real.getComponent().flattenToShortString());
                    dropLaunchState(item);
                    continue;
                }
                // PMS 解析出的 ActivityInfo 带着未改写的 ApplicationInfo：dataDir、
                // nativeLibraryDir、sourceDir 全指向真实目标包。ActivityThread 会拿它
                // 建 LoadedApk，Activity 侧路径就会和 Application 侧的沙箱分叉。这里
                // 把装载期改写结果整体搬过来（Mundo yy0.d 等价物），classLoader 也一并
                // 带上——Parcelable extras 的反序列化依赖它。
                loaded.patchInfo(info);
                Reflect.set(item, "mIntent", real);
                // ActivityInfo 的字段名随版本漂移（Mundo 用每 SDK 子类的
                // i()/j() 分别读/写同一位置）：A10+ 是 mInfo，更早的 ROM/分支
                // 上是 mActivityInfo。只写一个名字在另一形态上是静默空操作，
                // launch 会带着占坑 Info 跑，Activity 侧路径与主题全错。
                if (!Reflect.set(item, "mInfo", info)
                        && !Reflect.set(item, "mActivityInfo", info)) {
                    Log.w(TAG, "launch item has no ActivityInfo field: "
                            + item.getClass().getName());
                }
                // Mundo 每 SDK launch swap 对齐：mReferrer 统一写目标包名。
                // AMS 记录的 referrer 是宿主（壳发起 launch），目标侧
                // Activity.getReferrer() 返回宿主，"referrer == 自己包名 /
                // 已知来源"类自检全部落空。写目标包后 referrer 语义在目标
                // 视角自洽；onNewIntent 的 ReferrerIntent 保留 AMS 原值。
                Reflect.set(item, "mReferrer", loaded.targetPackage);
                Log.i(TAG, "launch swapped -> " + real.getComponent().flattenToShortString()
                        + " stub=" + (stub.getComponent() != null
                                ? stub.getComponent().getClassName() : "?")
                        + " lifecycle=" + lifecycleRequestName(tx));
            } catch (Throwable t) {
                Log.w(TAG, "swap item failed", t);
            }
        }
    }

    /**
     * 事务里的生命周期请求类型（诊断用）。
     *
     * <p>目标 Activity 只建记录不绘制（无 DecorView/VRI）时，根因之一是
     * ClientTransaction 没带 ResumeActivityItem——callbacks 执行完
     * onCreate 后不会进入 onResume，窗口自然不挂载。这里把类型打进
     * "launch swapped" 日志，方便对照下一次现场。</p>
     */
    private static String lifecycleRequestName(Object tx) {
        try {
            Object req = Reflect.get(tx, "mLifecycleStateRequest");
            return req == null ? "null" : req.getClass().getSimpleName();
        } catch (Throwable t) {
            return "?";
        }
    }

    /**
     * 壳页面接管时丢掉记录的 savedInstanceState。
     *
     * <p>进程被回收后 AMS 会带着原 ActivityRecord 的 state 重投 launch，
     * 那份 state 是目标 app 的（Fragment 类名、主题资源都属目标）。壳按
     * 自己的类加载器还原会 {@code Fragment$InstantiationException} 直接崩，
     * 日志里的 mcloud 现场即如此。壳是纯失败页，不需要任何目标状态。</p>
     */
    static void dropLaunchState(Object item) {
        if (item == null) {
            return;
        }
        Class<?> cls = item.getClass();
        for (String fn : new String[]{"mState", "mSavedInstanceState"}) {
            Field f = Reflect.findField(cls, fn);
            if (f != null) {
                try {
                    f.set(item, null);
                    break;
                } catch (Throwable ignored) {
                }
            }
        }
        Field persistent = Reflect.findField(cls, "mPersistentState");
        if (persistent != null) {
            try {
                persistent.set(item, null);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 把 NewIntentItem.mIntents 里的占坑 Intent 换回目标 Intent。
     *
     * <p>singleTop 复用、singleTask 回栈、CLEAR_TOP 重投等路径都走这里。
     * 目标 Activity 的 onNewIntent 必须拿到原始 Intent（含目标 extras/
     * data/flags），否则页面会按壳组件或空数据刷新。</p>
     */
    @SuppressWarnings("unchecked")
    private void swapNewIntent(Object item) {
        Object value = Reflect.get(item, "mIntents");
        if (!(value instanceof List)) {
            return;
        }
        List<Intent> intents = (List<Intent>) value;
        ApkLoader.Loaded loaded = CloneRuntime.loaded();
        if (loaded == null) {
            return;
        }
        int swapped = 0;
        for (int i = 0; i < intents.size(); i++) {
            Intent stub = intents.get(i);
            if (stub == null || !IntentRedirector.isStubIntent(stub)) {
                continue;
            }
            try {
                Intent real = IntentRedirector.extractRealIntent(stub);
                if (real == null || real == stub || real.getComponent() == null) {
                    continue;
                }
                real.setExtrasClassLoader(loaded.classLoader);
                // mIntents 的元素类型是 com.android.internal.content.ReferrerIntent，
                // ActivityThread.deliverNewIntents 会 checkcast。直接塞普通 Intent
                // 会在 onNewIntent 分发时 ClassCastException，必须保留原始类型与
                // mReferrer（启动来源语义）。
                Intent replacement = wrapReferrerIntent(stub, real);
                if (replacement == null) {
                    continue;
                }
                replacement.setExtrasClassLoader(loaded.classLoader);
                intents.set(i, replacement);
                swapped++;
            } catch (Throwable t) {
                Log.w(TAG, "new intent swap failed", t);
            }
        }
        if (swapped > 0) {
            Log.i(TAG, "new intent swapped: " + swapped);
        }
    }

    /**
     * 目标切换残留 / 启动循环守护的判定与记账。
     *
     * <p>状态落在沙箱数据目录（进程退出后 AMS 重建进程重投 launch，静态
     * 字段会丢）。格式：{@code component|ts|count}。同一组件在
     * {@link #THROTTLE_WINDOW_MS} 内累计超过 {@link #THROTTLE_LIMIT} 次
     * 判定为"目标启动即自行退出"循环：清零计数并返回 false（壳显示失败页
     * 后不再重发，用户手动重试从零开始）。</p>
     */
    private static boolean recordSwapAndCheckThrottle(ApkLoader.Loaded loaded,
            String component) {
        File file = new File(loaded.sandbox.dataDir(), "mm_launch_throttle");
        long now = android.os.SystemClock.elapsedRealtime();
        long ts = 0;
        int count = 0;
        String prev = readText(file);
        if (prev != null) {
            int p1 = prev.indexOf('|');
            int p2 = p1 >= 0 ? prev.indexOf('|', p1 + 1) : -1;
            if (p1 >= 0 && p2 > p1) {
                try {
                    ts = Long.parseLong(prev.substring(p1 + 1, p2));
                    count = Integer.parseInt(prev.substring(p2 + 1));
                } catch (NumberFormatException ignored) {
                    ts = 0;
                    count = 0;
                }
                if (!prev.substring(0, p1).equals(component)) {
                    ts = now;
                    count = 0;
                }
            }
        }
        if (now - ts > THROTTLE_WINDOW_MS) {
            count = 0;
            ts = now;
        }
        count++;
        if (count > THROTTLE_LIMIT) {
            writeText(file, component + "|" + ts + "|0");
            return false;
        }
        writeText(file, component + "|" + ts + "|" + count);
        return true;
    }

    private static String readText(File file) {
        try {
            if (!file.isFile()) {
                return null;
            }
            java.io.FileInputStream in = new java.io.FileInputStream(file);
            try {
                byte[] buf = new byte[512];
                int n = in.read(buf);
                return n > 0 ? new String(buf, 0, n) : null;
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeText(File file, String value) {
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(file);
            try {
                out.write(value.getBytes());
                out.flush();
                java.io.FileDescriptor fd = out.getFD();
                fd.sync();
            } finally {
                out.close();
            }
        } catch (Throwable t) {
            Log.w(TAG, "throttle write failed", t);
        }
    }

    /**
     * NewIntentItem 的列表元素是 ReferrerIntent（Intent 子类）。按原始元素
     * 类型重建，保留 mReferrer；框架版本无该类时返回 null 放弃替换，
     * 避免把错误类型交给 checkcast。
     */
    private static Intent wrapReferrerIntent(Intent original, Intent real) {
        try {
            Class<?> riClass = original.getClass();
            if (!"com.android.internal.content.ReferrerIntent".equals(riClass.getName())) {
                return real;
            }
            Object referrer = Reflect.get(original, "mReferrer");
            java.lang.reflect.Constructor<?> ctor = riClass.getConstructor(
                    Intent.class, String.class);
            ctor.setAccessible(true);
            return (Intent) ctor.newInstance(real, referrer instanceof String
                    ? (String) referrer : null);
        } catch (Throwable t) {
            Log.w(TAG, "referrer intent wrap failed", t);
            return null;
        }
    }
}
