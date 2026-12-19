package com.minimundo.next.clone;

import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import com.minimundo.next.core.Engine;

import java.io.FileInputStream;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 克隆运行时门面：装配装载器、Instrumentation 与事务桥，并提供"无 UI 交接"入口。
 *
 * <p>与 Mundo 的 supervisor 门面（{@code top.bienvenido.mundo.supervisor}）对应，
 * 但只服务单目标克隆：一个进程、一个目标、宿主零界面。装配顺序有讲究——
 * 必须在任何目标 Activity 启动之前完成（Instrumentation 换掉、事务桥挂上），
 * 否则第一跳就会漏成 stub 空壳。</p>
 */
public final class CloneRuntime {

    private static final String TAG = "MiniMundo";

    private static volatile ApkLoader.Loaded sLoaded;
    private static volatile boolean sInstalled;
    private static volatile boolean sLoadFailed;
    private static volatile String sFailure;

    /**
     * prepare（I/O 段）后台预装载。createPackageContext（PackageParser
     * 解析 + 大包 Resources/ClassTable 构建）耗时较长且会占住主线程。
     * prepare 段只包含引擎操作与系统 I/O，线程安全；目标代码段
     * （finish/makeApplication）仍留在主线程。这里用单后台线程执行
     * prepare，主线程轮询衔接（见 launchNonBlocking）。
     */
    private static final ExecutorService sPreparePool =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "mm-preload");
                t.setDaemon(true);
                return t;
            });
    private static volatile Future<ApkLoader.Prepared> sPrepare;

    private CloneRuntime() {
    }

    public static boolean installed() {
        return sInstalled;
    }

    public static ApkLoader.Loaded loaded() {
        return sLoaded;
    }

    /** 装载失败原因；未失败返回 null。 */
    public static String failureMessage() {
        return sFailure;
    }

    public static boolean failed() {
        return sLoadFailed;
    }

    /** 当前目标与已装载目标是否一致；用于切换目标后的状态提示。 */
    public static boolean targetMatchesLoaded() {
        ApkLoader.Loaded loaded = sLoaded;
        return loaded == null || (loaded.targetPackage != null
                && loaded.targetPackage.equals(CloneConfig.target()));
    }

    /** 目标切换时清掉进程内装载状态；由 {@link TargetResetReceiver} 调用。 */
    public static synchronized void reset() {
        Future<ApkLoader.Prepared> f = sPrepare;
        if (f != null) {
            f.cancel(true);
        }
        sPrepare = null;
        sLoaded = null;
        sLoadFailed = false;
        sFailure = null;
        JobDispatcher.releaseAll();
        TargetActivities.reset();
        VirtualComponentResolver.clear();
        Log.i(TAG, "clone runtime state reset");
    }

    private static void markFailure(String stage, Throwable t) {
        sLoadFailed = true;
        String msg = t != null ? t.toString() : "unknown";
        sFailure = stage + ": " + msg;
        Log.e(TAG, "clone load failed (no retry): " + sFailure, t);
        noteLoadState(true, sFailure);
    }

    /** 装载状态落盘（:target 写，主进程诊断读）。异常静默：诊断通道不反噬装载。 */
    private static void noteLoadState(boolean failed, String message) {
        noteLoadState(CloneConfig.target(), failed, message);
    }

    private static void noteLoadState(String target, boolean failed, String message) {
        try {
            LoadState.write(Engine.context(), target, failed, message);
        } catch (Throwable t) {
            Log.w(TAG, "load state write failed", t);
        }
    }

    /**
     * 目标不匹配（本进程装载的是 A，配置要求 B）。
     *
     * <p>不能按新目标写 LoadState：进程里实际装载的仍是 A，宿主只有读到 A
     * 才能判定该进程过期并清理。写成 B 会让宿主以为"进程已经是对的目标"，
     * 于是每次启动都往这个毒化进程里投，用户只能手动取消目标再重选。</p>
     */
    private static void markTargetMismatch() {
        ApkLoader.Loaded loaded = sLoaded;
        String loadedTarget = loaded != null ? loaded.targetPackage : null;
        String wanted = CloneConfig.target();
        sLoadFailed = true;
        sFailure = "target-changed: loaded=" + loadedTarget + " wanted=" + wanted;
        Log.e(TAG, "clone target mismatch (no retry in this process): " + sFailure);
        if (loadedTarget != null) {
            noteLoadState(loadedTarget, true, sFailure);
        }
    }

    /**
     * provider 阶段的进程身份手术（对齐 Mundo installContentProviders hook）：
     * 改进程名（Process.setArgV0 + mBoundApplication.processName）、把
     * mBoundApplication.appInfo 换成目录已对齐沙箱的目标 ApplicationInfo。
     *
     * <p>全部在目标 dex 装载前完成——加固包（360 jiagu）在 StubApp 解密阶段
     * 读 /proc/self/cmdline 与 ApplicationInfo，进程名与 dataDir 此时必须
     * 已就位（provider 安装期 ProcessState 即应报告目标包名）。</p>
     */
    public static void prepareProcessIdentity(Context host) {
        String target = CloneConfig.target();
        if (target == null) {
            return;
        }
        // 单进程克隆：进程名维持目标包名。
        String identity = target;
        try {
            ApkLoader.setProcessName(identity);
        } catch (Throwable t) {
            Log.w(TAG, "prepare setArgV0 failed", t);
        }
        try {
            ApkLoader.setCommName(identity);
        } catch (Throwable t) {
            Log.w(TAG, "prepare set comm failed", t);
        }
        try {
            Object thread = ActivityThreadCompat.current();
            Object bound = Reflect.get(thread, "mBoundApplication");
            if (bound != null) {
                Reflect.set(bound, "processName", identity);
                Log.i(TAG, "mBoundApplication.processName -> " + identity);
            }
        } catch (Throwable t) {
            Log.w(TAG, "mBoundApplication rewrite failed", t);
        }
        VirtualPackageStore.Record virtual = new VirtualPackageStore(host).get(target);
        try {
            android.content.pm.ApplicationInfo ai = virtual != null
                    ? VirtualPackageParser.parse(virtual).applicationInfo
                    : host.getPackageManager().getApplicationInfo(target, 0);
            if (virtual != null) {
                VirtualApkLoader.rewriteApplicationInfo(ai, virtual,
                        Sandbox.of(host).dataDir());
            }
            ApkLoader.alignApplicationInfo(ai);
            Object thread = ActivityThreadCompat.current();
            Object bound = Reflect.get(thread, "mBoundApplication");
            if (bound != null) {
                Reflect.set(bound, "appInfo", ai);
                Log.i(TAG, "mBoundApplication.appInfo -> " + target
                        + " dataDir=" + ai.dataDir);
            }
        } catch (Throwable t) {
            Log.w(TAG, "mBoundApplication.appInfo rewrite failed", t);
        }
        // VMRuntime 身份 + 平台行为豁免 + DdmHandleAppName +
        // Telephony 静态缓存清理。必须在
        // ServiceCacheHook/ServiceManagerHook 之后（清缓存重取才命中代理）。
        try {
            com.minimundo.next.core.VmIdentity.apply(host, target,
                    com.minimundo.next.clone.Sandbox.of(host).dataDir().getAbsolutePath());
        } catch (Throwable t) {
            Log.w(TAG, "vm identity failed", t);
        }
        try {
            com.minimundo.next.core.LogCapture.event("process-identity-after-prepare "
                    + processIdentitySnapshot(host));
        } catch (Throwable t) {
            Log.w(TAG, "process identity snapshot failed", t);
        }
    }

    /**
     * 进程身份全景快照（诊断用）：字节系（番茄/番茄畅听）等目标靠
     * {@code MuteApplicationStub} 判断"是否主进程"来决定是否做完整初始化
     * （含 {@code RpcService.init}）。当它读到宿主进程名
     * （{@code com.minimundo.next:target}）时判为非主进程，onCreate 2ms 空转，
     * 连锁引发 {@code UninitializedPropertyAccessException} / {@code RpcService}
     * 未初始化崩溃。把目标判主进程可能读到的每个来源都打印出来定位缺口。
     */
    public static String processIdentitySnapshot(Context host) {
        StringBuilder sb = new StringBuilder();
        sb.append("getProcessName=").append(safeGetProcessName());
        sb.append(" cmdline=").append(readProcFile("/proc/self/cmdline"));
        sb.append(" comm=").append(readProcFile("/proc/self/comm"));
        try {
            Object bound = Reflect.get(ActivityThreadCompat.current(), "mBoundApplication");
            sb.append(" boundProcessName=").append(Reflect.get(bound, "processName"));
            Object ai = Reflect.get(bound, "appInfo");
            sb.append(" aiPkg=").append(Reflect.get(ai, "packageName"));
            sb.append(" aiProcessName=").append(Reflect.get(ai, "processName"));
            sb.append(" aiClass=").append(Reflect.get(ai, "className"));
            sb.append(" aiFactory=").append(Reflect.get(ai, "appComponentFactory"));
        } catch (Throwable t) {
            sb.append(" boundErr=").append(t.getClass().getSimpleName());
        }
        sb.append(" ams=").append(amsProcessName(host));
        return sb.toString();
    }

    private static String safeGetProcessName() {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                String n = Application.getProcessName();
                if (n != null) {
                    return n;
                }
            }
        } catch (Throwable ignored) {
        }
        return "null";
    }

    private static String readProcFile(String path) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(path);
            byte[] buf = new byte[256];
            int n = in.read(buf);
            if (n > 0) {
                int end = 0;
                while (end < n && buf[end] != 0 && buf[end] != '\n') {
                    end++;
                }
                return new String(buf, 0, end, "UTF-8");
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
        return "null";
    }

    /** 模拟字节系经 AMS 查自己 pid 的 processName（binder 身份，无法改写）。 */
    private static String amsProcessName(Context host) {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager)
                    host.getSystemService(Context.ACTIVITY_SERVICE);
            List<android.app.ActivityManager.RunningAppProcessInfo> list =
                    am.getRunningAppProcesses();
            if (list != null) {
                int pid = Process.myPid();
                for (android.app.ActivityManager.RunningAppProcessInfo info : list) {
                    if (info.pid == pid) {
                        return info.processName;
                    }
                }
            }
        } catch (Throwable ignored) {
            return "err";
        }
        return "not-found";
    }

    /** 虚拟目标已解析出 ApplicationInfo 时复用同一身份准备流程，不查系统 PMS。 */
    static void prepareProcessIdentity(Context host, android.content.pm.ApplicationInfo ai) {
        if (ai == null) {
            return;
        }
        try {
            ApkLoader.alignApplicationInfo(ai);
            Object bound = Reflect.get(ActivityThreadCompat.current(), "mBoundApplication");
            if (bound != null) {
                Reflect.set(bound, "appInfo", ai);
            }
        } catch (Throwable t) {
            Log.w(TAG, "virtual bound ApplicationInfo rewrite failed", t);
        }
    }

    /**
     * 只装配钩子（Instrumentation + 事务桥），装载目标延后。
     *
     * <p>对齐 Mundo 初始化时序：bind 阶段（provider onCreate）只装引擎 hook，
     * 目标装载发生在首个 launch 事务（此时 handleBindApplication 已完成、
     * Application/providers 全就绪、进程状态正常）——加固包（360 jiagu）在
     * bind 中途跑 StubApp 解密会因环境校验失败返回 JNI_ERR。</p>
     */
    public static void install(Context host) {
        if (!CloneConfig.enabled() || sInstalled) {
            return;
        }
        try {
            installInstrumentation();
            new LaunchActivityBridge(LaunchActivityBridge.resolveExecuteTransactionId())
                    .install();
            sInstalled = true;
            Log.i(TAG, "clone hooks ready for " + CloneConfig.target() + " (lazy load)");
        } catch (Throwable t) {
            Log.e(TAG, "clone runtime install failed", t);
            markFailure("install", t);
        }
    }

    /**
     * 后台预装载 I/O 段（prepare）。幂等——重复调用只在首次投递。
     * 装载失败走 sLoadFailed 常规路径（launchNonBlocking/ensureLoaded 统一消费）。
     */
    public static synchronized void preloadAsync() {
        if (sLoaded != null || sLoadFailed || sPrepare != null) {
            return;
        }
            sPrepare = sPreparePool.submit(() -> {
                com.minimundo.next.core.LogCapture.event("prepare-begin target=" + CloneConfig.target());
            ApkLoader.Prepared p = prepareTarget();
            Log.i(TAG, "prepare done (bg): " + CloneConfig.target());
            com.minimundo.next.core.LogCapture.event("prepare-done");
            return p;
        });
    }

    /**
     * :target 进程启动最早时机（Application.onCreate）就投递后台 prepare。
     *
     * <p>原先 prepare 只在 {@code launchNonBlocking} 里起，那时代理 Activity
     * 已经在建窗口、解资源，主线程只能干等 prepare 完成。提前到
     * Application.onCreate 后，createPackageContext / dex 校验 / so 解压
     * 与框架后续的 Activity 启动重叠，首次打开目标的等待时间直接少掉这一段。</p>
     */
    public static void preloadOnProcessStart() {
        try {
            if (!TargetProcess.isTarget()) {
                return;
            }
            // Engine.attach 已在 attachBaseContext 里 load 过一次；这里与
            // launchNonBlocking 的读取语义对齐，覆盖 attach 异常的边角。
            CloneConfig.load(Engine.context());
            String target = CloneConfig.target();
            if (target == null) {
                return;
            }
            // 进程一起来就落盘"我在装谁"：宿主据此判断 :target 是否过期。
            // 只写装载完成态的话，装载期间宿主读到的还是上一个目标，会把正在
            // 装载新目标的进程误判成过期进程杀掉。放主线程是为了让标记先于
            // 任何 launch intent 生效（一次小文件 fsync，代价在启动期可忽略）。
            try {
                LoadState.write(Engine.context(), target, false, "loading");
            } catch (Throwable ignored) {
            }
            preloadAsync();
            Log.i(TAG, "prepare kicked at process start: " + target);
        } catch (Throwable t) {
            Log.w(TAG, "process-start preload skipped", t);
        }
    }

    /**
     * 幂等装载目标（须在主线程）。失败后标记不再重试，避免每次启动都重复
     * 慢失败；宿主继续以 stub 空壳运行。
     *
     * <p>若已有后台预装载（preloadAsync），阻塞等待其完成（仍可能在
     * 后台线程跑）后执行主线程 finish 段；无预载时同步跑完整装载。</p>
     *
     * <p>目标代码必须全部在主线程执行：部分 Provider 在无 Looper 的线程
     * new Handler 会直接 RuntimeException；
     * androidx.startup/Lifecycle 显式校验
     * {@code Looper.myLooper == Looper.getMainLooper}（引用比较），
     * InitializationProvider 失败会连锁崩 MainActivity。因此 finish 段
     * 保持同步执行；prepare 段的耗时已由后台线程消化。</p>
     */
    public static synchronized ApkLoader.Loaded ensureLoaded() {
        // 目标进程启动后配置可能已被宿主改过；重新读 prefs，避免沿用
        // 旧目标。正常情况下 TargetResetReceiver 已退出本进程，这里只
        // 处理广播延迟/被系统拦截时的兜底。
        try {
            CloneConfig.load(Engine.context());
        } catch (Throwable ignored) {
        }
        if (sLoaded != null && !targetMatchesLoaded()) {
            markTargetMismatch();
            return null;
        }
        if (sLoaded != null || sLoadFailed) {
            return sLoaded;
        }
        try {
            sLoaded = ApkLoader.finish(ensurePreparedBlocking());
            Log.i(TAG, "clone runtime ready for " + CloneConfig.target());
            if (com.minimundo.next.core.CompatFlags.watchdog()) {
                com.minimundo.next.core.MainThreadWatchdog.start();
            }
            noteLoadState(false, null);
        } catch (Throwable t) {
            markFailure("load", t);
        }
        return sLoaded;
    }

    /**
     * 非阻塞装载 + handoff（主线程轮询形态）。
     *
     * <p>返回 {@code true} 表示本轮已出结果（装载完成并 handoff、或装载失败
     * 走 stub 空壳），调用方可收尾；{@code false} 表示 prepare 仍在后台线程
     * 跑，调用方应继续轮询（建议 50ms 间隔）。finish 段（目标代码执行，
     * 必须在主线程）在本方法内同步执行——耗时部分已在 prepare 阶段
     * 后台完成，主线程只剩 makeApplication 段。</p>
     *
     * @return 是否已出结果
     */
    public static synchronized boolean launchNonBlocking(Context host) {
        try {
            CloneConfig.load(Engine.context());
        } catch (Throwable ignored) {
        }
        if (sLoaded != null && !targetMatchesLoaded()) {
            markTargetMismatch();
            return true;
        }
        if (sLoaded != null) {
            handoff(host);
            return true;
        }
        if (sLoadFailed) {
            Log.w(TAG, "clone launch skipped: load failed");
            return true;
        }
        preloadAsync();
        Future<ApkLoader.Prepared> f = sPrepare;
        if (f != null && !f.isDone()) {
            return false;
        }
        try {
            sLoaded = ApkLoader.finish(ensurePreparedBlocking());
            Log.i(TAG, "clone runtime ready for " + CloneConfig.target());
            if (com.minimundo.next.core.CompatFlags.watchdog()) {
                com.minimundo.next.core.MainThreadWatchdog.start();
            }
            noteLoadState(false, null);
            handoff(host);
        } catch (Throwable t) {
            markFailure("load", t);
        }
        return true;
    }

    /** 等预载 future 时每轮最多阻塞这么久，用来插进度日志。 */
    private static final long PREPARE_SLICE_MS = 3_000L;

    /**
     * 阻塞取 prepare 的上限：超过就判定装载失败（对齐 Mundo 的硬超时语义）。
     */
    private static final long PREPARE_HARD_CAP_MS = 60_000L;

    /**
     * 进度日志上报节点（ms）：避免每 3 秒刷屏，只在 10s/30s/45s 各打一次。
     */
    private static final long[] LOG_MARKS = {10_000L, 30_000L, 45_000L};

    /**
     * 阻塞取 prepare 产物：有预载 future 等 future，否则同步跑。
     *
     * <p>原来是裸 {@code f.get()}——主线程在这里一等可以无限久，真机上表现
     * 就是开屏几十秒白屏 + 系统弹"无响应"。改成按 {@link #PREPARE_SLICE_MS}
     * 切片等，每片超时就打一行进度（限频），超过 {@link #PREPARE_HARD_CAP_MS}
     * 直接失败走 stub。</p>
     */
    private static ApkLoader.Prepared ensurePreparedBlocking() throws Exception {
        Future<ApkLoader.Prepared> f = sPrepare;
        if (f == null) {
            return prepareTarget();
        }
        long started = android.os.SystemClock.uptimeMillis();
        int nextLogIdx = 0;
        while (true) {
            try {
                return f.get(PREPARE_SLICE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException slice) {
                long waited = android.os.SystemClock.uptimeMillis() - started;
                boolean mainCaller = android.os.Looper.myLooper()
                        == android.os.Looper.getMainLooper();
                // 仅在 10s / 30s / 45s 三节点打印进度，避免每 3 秒刷屏。
                while (nextLogIdx < LOG_MARKS.length && waited >= LOG_MARKS[nextLogIdx]) {
                    Log.w(TAG, "clone prepare still running: waited " + waited + "ms"
                            + (mainCaller ? " on main thread" : ""));
                    nextLogIdx++;
                }
                if (waited >= PREPARE_HARD_CAP_MS) {
                    throw new IllegalStateException(
                            "clone prepare timed out after " + waited + "ms");
                }
            }
        }
    }

    /** Virtual records are authoritative even if the same package is installed. */
    private static ApkLoader.Prepared prepareTarget() throws Exception {
        Context host = Engine.context();
        String target = CloneConfig.target();
        VirtualPackageStore.Record record = new VirtualPackageStore(host).get(target);
        return record != null ? VirtualApkLoader.prepare(host, record)
                : ApkLoader.prepare(host, target);
    }

    private static void handoff(Context host) {
        ApkLoader.Loaded loaded = sLoaded;
        if (loaded == null || loaded.launcherIntent == null) {
            Log.w(TAG, "clone launch skipped: launcher unavailable");
            return;
        }
        Intent stub = IntentRedirector.redirect(host, loaded.launcherIntent);
        host.startActivity(stub);
        Log.i(TAG, "clone handoff -> " + IntentRedirector.describe(loaded.launcherIntent));
    }

    /**
     * 无 UI 交接（入口时序，验证形态）：在入口 Activity 的
     * Application 上下文里装载目标（加固包在此解密），再 redirect 成
     * stub intent 交事务桥换绑。二级导航依赖此时序。
     */
    public static void launch(android.content.Context host) {
        ensureLoaded();
        handoff(host);
    }

    private static void installInstrumentation() throws Exception {
        Object thread = ActivityThreadCompat.current();
        Object current = Reflect.get(thread, "mInstrumentation");
        if (current instanceof CloneInstrumentation) {
            return;
        }
        if (current instanceof Instrumentation) {
            Instrumentation inst = new CloneInstrumentation((Instrumentation) current);
            // 手动 new 的 Instrumentation 缺 ActivityThread 关联（系统的
            // 是 ActivityThread.attach 里 init 出来的）。缺 mThread 会让
            // Instrumentation.getFactory 走 "Uninitialized ActivityThread,
            // disabling AppComponentFactory" 兜底——目标声明的
            // AppComponentFactory（梆梆等壳用它做 Application 实例化前的早期
            // native 初始化）被替换成 DEFAULT，壳初始化链断裂，attach 的 JNI
            // 段可能直接 SEGV_ACCERR。无 factory 逻辑的 app 不受影响。
            // init(ActivityThread) 是
            // hidden public API，只填 mThread 与 mMessageHandler，无副作用。
            try {
                // 不假设 init 的固定签名，而是枚举 Instrumentation 中所有
                // 名为 init 的 declared 方法，按实际参数
                // 表逐一构造实参：首参 ActivityThread 必填；后续参数按类型
                // 匹配填充（Instrumentation→current、boolean→false、其他
                // 引用类型→null）。对任意 ROM 的签名变体自适应。
                Class<?> at = Class.forName("android.app.ActivityThread");
                boolean ok = false;
                for (Method m : Instrumentation.class.getDeclaredMethods()) {
                    if (!"init".equals(m.getName())) continue;
                    Class<?>[] ps = m.getParameterTypes();
                    if (ps.length == 0 || ps[0] != at) continue;
                    Object[] args = new Object[ps.length];
                    // args[0] 必须是 ActivityThread；后续参数从 i=1 开始填。
                    args[0] = thread;
                    boolean filled = true;
                    for (int i = 1; i < ps.length; i++) {
                        Class<?> p = ps[i];
                        if (p == Instrumentation.class) {
                            args[i] = current;
                        } else if (p == boolean.class) {
                            args[i] = Boolean.FALSE;
                        } else if (p.isPrimitive()) {
                            filled = false;
                            break;
                        } else {
                            args[i] = null;
                        }
                    }
                    if (!filled) continue;
                    m.setAccessible(true);
                    Log.i(TAG, "instrumentation init candidate: "
                            + java.util.Arrays.toString(ps));
                    m.invoke(inst, args);
                    Log.i(TAG, "instrumentation init ok");
                    ok = true;
                    break;
                }
                if (!ok) Log.w(TAG, "no matching Instrumentation.init found");
            } catch (Throwable t) {
                Log.w(TAG, "instrumentation init failed", t);
            }
            Reflect.set(thread, "mInstrumentation", inst);
            Log.i(TAG, "mInstrumentation replaced");
        }
    }
}
