package com.minimundo.next.clone;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.FileNotFoundException;

/** 清单占坑 ContentProvider，按 authority 转发到目标已装载的 provider。 */
public class CloneStubProvider extends ContentProvider {

    private static final String TAG = "MiniMundo";

    /**
     * 非主线程调用方的 attach 等待上限。
     *
     * <p>目标 provider 的 {@code onCreate} 可能与目标自己的 SerialWorker 互相等，
     * 死等到这里超时是最后手段。</p>
     */
    private static final long ATTACH_WAIT_MS = 15_000L;

    /**
     * 主线程调用方的 attach 等待上限：必须显著小于系统 input ANR 阈值（5s）。
     *
     * <p>主线程一旦等超过 5 秒，系统就弹"应用无响应"，用户只能选等待；实测
     * 15s 的死等必然触发 ANR 弹窗（logs13 启动阶段 15.05s 一次输入 ANR）。
     * 宁可让这一次 provider 调用失败（上层拿到 null 走降级），也不要把主线程
     * 钉死。</p>
     */
    private static final long MAIN_THREAD_ATTACH_WAIT_MS = 2_500L;

    private static final java.util.List<ContentProvider> ATTACHED =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * 本实例在清单里登记的占坑 authority（attachInfo 期捕获）。
     * 类名数字解析法对非内部类实例（主类直接 attach）拿不到槽位号，
     * attachInfo 的 ProviderInfo.authority 是唯一可靠来源。
     */
    private volatile String mStubAuthority;

    @Override
    public void attachInfo(android.content.Context context, android.content.pm.ProviderInfo info) {
        super.attachInfo(context, info);
        if (info != null && info.authority != null && mStubAuthority == null) {
            // authorities 可能分号分隔多个，占坑壳只声明单个；取首段防御。
            String first = info.authority.split(";")[0].trim();
            if (!first.isEmpty()) {
                mStubAuthority = first;
            }
        }
        if (!ATTACHED.contains(this)) {
            ATTACHED.add(this);
        } else {
            extendAuthorities();
        }
    }

    /** 把目标 authority 并入占坑壳的 mAuthorities，避免 validateIncomingAuthority 拒绝。 */
    public static void extendAuthorities() {
        java.util.Set<String> merged = new java.util.LinkedHashSet<>();
        for (android.content.pm.ProviderInfo info : ProviderRegistry.infos()) {
            if (info == null || info.authority == null) {
                continue;
            }
            for (String a : info.authority.split(";")) {
                if (!a.trim().isEmpty()) {
                    merged.add(a.trim());
                }
            }
        }
        if (merged.isEmpty()) {
            return;
        }
        for (ContentProvider p : ATTACHED) {
            Object single = Reflect.get(p, "mAuthority");
            if (single instanceof String) {
                merged.add((String) single);
            }
            String[] cur = (String[]) Reflect.get(p, "mAuthorities");
            if (cur != null) {
                merged.addAll(java.util.Arrays.asList(cur));
            }
            Reflect.set(p, "mAuthority", null);
            Reflect.set(p, "mAuthorities", merged.toArray(new String[0]));
        }
        Log.i(TAG, "extendAuthorities: attached=" + ATTACHED.size()
                + " merged=" + merged.size());
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    /** 占坑 URI 形如 content://<host>.provider.stubN/<realAuthority>/<path>。 */
    static Uri realUri(Uri uri) {
        if (uri == null) {
            return null;
        }
        String auth = uri.getAuthority();
        if (auth == null || auth.indexOf(ProviderRegistry.STUB_SUFFIX) < 0) {
            return uri;
        }
        String s = uri.toString();
        String pfx = "content://" + auth + "/";
        if (!s.startsWith(pfx)) {
            return null;
        }
        return Uri.parse("content://" + s.substring(pfx.length()));
    }

    static ContentProvider resolve(Uri uri) {
        Uri real = realUri(uri);
        return real != null ? resolveAuthority(real.getAuthority()) : null;
    }

    /** 正在按需实例化的 authority（防重入：目标 provider 的 onCreate 里可能再查自己）。 */
    private static final java.util.Set<String> CREATING =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 按需实例化失败过的 authority，避免每次请求都重跑一遍异常路径。 */
    private static final java.util.Set<String> CREATE_FAILED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * 目标 provider 实例化专用线程池（带 Looper，见 runOnProviderThread）。
     *
     * <p>单个线程不够用：目标 provider 的 {@code onCreate} 里常常再发起一次
     * {@code ContentResolver.call}（com.excelliance 的 PluginManagerProvider 就是
     * 在 attachBaseContext 里去取 process config）。若只有一个线程，第二次调用
     * 被 post 到同一条已被占住的 Looper 上，等 10 秒 latch 超时后整个 provider
     * 初始化失败。多开几条线程让这类嵌套调用能并行推进。</p>
     */
    private static final java.util.List<android.os.HandlerThread> PROVIDER_THREADS =
            new java.util.ArrayList<>();

    /** 当前线程是否是 provider 线程。重入判定见 {@link #runOnProviderThread}。 */
    static final ThreadLocal<Boolean> ON_PROVIDER_THREAD = new ThreadLocal<>();

    private static final int PROVIDER_THREAD_COUNT = 3;

    /**
     * 取真实 provider 实例：先查已装进本进程的实例表，没有再按清单声明
     * <b>按需实例化</b>。
     *
     * <p>{@link ProviderInstaller#install} 只装 processName 等于目标包/当前进程的
     * provider；声明在其它进程的（多开/插件框架常见）不会预先装上，实例表里
     * 也就没有。旧实现在这种情况下直接返回 null，客户端拿到空 Bundle 后判
     * "provider 调用失败"（如 com.excelliance 的
     * {@code pluginmanager call failed!}）。克隆环境所有组件都跑在同一进程，
     * 按需在目标 ClassLoader 上建实例并 attach 才是语义正确的兜底。</p>
     */
    /** 将同一 ProviderInfo 声明的全部 authority 绑定到同一个实例。 */
    static void registerCreatedProvider(ContentProvider created,
                                       android.content.pm.ProviderInfo info) {
        ProviderRegistry.register(info != null ? info.authority : null, created, info);
    }

    static ContentProvider resolveAuthority(String authority) {
        if (authority == null) {
            return null;
        }
        ContentProvider p = ProviderRegistry.get(authority);
        if (p != null) {
            return p;
        }
        if (CREATE_FAILED.contains(authority) || !CREATING.add(authority)) {
            return null;
        }
        try {
            android.content.pm.ProviderInfo info = ProviderRegistry.info(authority);
            ApkLoader.Loaded loaded = CloneRuntime.loaded();
            if (loaded == null) {
                // makeApplication 期间目标的 Application 构造/attachBaseContext
                // 就会查自己的 provider，此时正式句柄还没发布，用装载中的句柄。
                loaded = CloneInstrumentation.pendingLoaded();
            }
            if (info == null || info.name == null) {
                CREATE_FAILED.add(authority);
                Log.w(TAG, "lazy provider no declaration: " + authority);
                return null;
            }
            if (loaded == null || loaded.classLoader == null
                    || loaded.pluginContext == null) {
                // 装载还没走到能提供句柄的阶段：不能拉黑，否则目标随后的
                // 每次重试都直接吃 null（启动卡 loading 的成因之一）。
                Log.w(TAG, "lazy provider deferred (no handle yet): " + authority);
                return null;
            }
            Class<?> cls = Class.forName(info.name, true, loaded.classLoader);
            final ContentProvider created = (ContentProvider) cls.newInstance();
            final android.content.pm.ProviderInfo attachInfo = info;
            final Context targetCtx = loaded.pluginContext;
            // attachInfo 会跑目标 provider 的 onCreate。系统里 provider 在
            // 目标进程主线程创建（自带 Looper）；这里请求可能来自应用的
            // 工作线程，直接建会撞 "Can't create handler inside thread that
            // has not called Looper.prepare()"（com.excelliance 现场），
            // 所以固定切到主线程。
            final Throwable[] attachError = new Throwable[1];
            final Runnable attach = new Runnable() {
                @Override
                public void run() {
                    try {
                        created.attachInfo(targetCtx, attachInfo);
                    } catch (Throwable t) {
                        attachError[0] = t;
                    }
                }
            };
            // 调用方本身正跑在目标代码里（典型：目标的 ApplicationProxy.attachBaseContext
            // 里回头调自己的 PluginManagerProvider）时，不能把 attach 甩到 provider
            // 线程：目标 attach 用一把静态锁，甩出去的那条线程会等这把锁，而持有锁的
            // 调用方又在等我们 —— 实测互等 15s 后 provider 超时，主线程的
            // TrampolineService.onCreate 同步等这次调用，直接 input ANR 14.2s
            // （logs14）。此时就地执行：同线程重入静态锁是安全的，最坏是目标自己
            // 的嵌套调用拿到 null 抛 "pluginmanager call failed" —— 快速失败，
            // 不再拖死主线程。
            if (callerInsideTarget(loaded, attachInfo)) {
                Log.i(TAG, "provider attach inline on target caller: " + authority);
                runMarked(attach);
            } else {
                runOnProviderThread(attach);
            }
            if (attachError[0] != null) {
                throw attachError[0];
            }
            // 一个 ProviderInfo 可声明分号分隔的多个 authority。全部绑定同一实例，
            // 否则经第二条 authority 访问时会再次执行 onCreate。
            registerCreatedProvider(created, attachInfo);
            Log.i(TAG, "lazy provider created: " + info.name + " -> " + attachInfo.authority);
            return created;
        } catch (Throwable t) {
            CREATE_FAILED.add(authority);
            Log.w(TAG, "lazy provider create failed: " + authority, t);
            return null;
        } finally {
            CREATING.remove(authority);
        }
    }


    /**
     * 当前线程是否已经在执行目标代码（栈里有目标包名的帧）。
     *
     * <p>这是判断"能否就地 attach"的唯一可靠信号：目标的 attach 序列持有静态锁，
     * 只有同线程重入才安全。栈只走前 {@link #STACK_SCAN_FRAMES} 帧，且只在
     * 按需实例化 provider 时调用一次。</p>
     */
    private static boolean callerInsideTarget(ApkLoader.Loaded loaded,
                                              android.content.pm.ProviderInfo info) {
        String pkg = loaded != null && loaded.targetPackage != null
                ? loaded.targetPackage : null;
        if (pkg == null && info != null && info.packageName != null) {
            pkg = info.packageName;
        }
        if (pkg == null) {
            return false;
        }
        StackTraceElement[] stack;
        try {
            stack = Thread.currentThread().getStackTrace();
        } catch (Throwable t) {
            return false;
        }
        int frames = Math.min(stack.length, STACK_SCAN_FRAMES);
        for (int i = 0; i < frames; i++) {
            String cls = stack[i].getClassName();
            if (cls != null && cls.startsWith(pkg)) {
                return true;
            }
        }
        return false;
    }

    private static final int STACK_SCAN_FRAMES = 40;

    /**
     * 在<b>本引擎自建的带 Looper 线程</b>上执行并等待完成。
     *
     * <p>目标 provider 的 {@code onCreate} 会 {@code new Handler()}，要求当前线程
     * 有 Looper；系统里这发生在目标进程主线程。这里不能借用应用主线程：
     * 主线程可能正阻塞在同一 provider 的调用链上（excelliance 现场：主线程在
     * TrampolineService.onCreate 里等自家 SerialWorker，而 SerialWorker 正在等
     * 我们的 latch → 互相等死 10 秒）。自建线程与调用方、与应用主线程都无耦合。</p>
     */
    static void runOnProviderThread(final Runnable task) throws InterruptedException {
        // 已经站在 provider 线程上：这是目标 provider 的 onCreate 回调进来的嵌套
        // 调用。post 到自己的 Looper 再等 latch 是必然超时的死等（Looper 被自己
        // 占着），只能就地执行。当前线程本来就有 Looper，语义与系统里 provider
        // 在自身进程主线程上创建一致。
        if (Boolean.TRUE.equals(ON_PROVIDER_THREAD.get())) {
            runMarked(task);
            return;
        }
        final android.os.HandlerThread thread = pickProviderThread();
        android.os.Looper looper = thread != null ? thread.getLooper() : null;
        if (looper == null) {
            // HandlerThread 刚 start 时 Looper 可能还没就绪。目标 provider 的
            // onCreate 本来就要 Looper，这里没有就只能在调用线程就地执行
            // （调用线程若也没 Looper，attachInfo 会自己抛更具体的异常）。
            Log.w(TAG, "provider thread looper not ready, run inline");
            runMarked(task);
            return;
        }
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        markBusy(thread, +1);
        boolean posted = new android.os.Handler(looper).post(new Runnable() {
            @Override
            public void run() {
                try {
                    runMarked(task);
                } finally {
                    markBusy(thread, -1);
                    latch.countDown();
                }
            }
        });
        if (!posted) {
            markBusy(thread, -1);
            throw new IllegalStateException("provider thread rejected task");
        }
        boolean mainCaller = android.os.Looper.myLooper() == android.os.Looper.getMainLooper();
        long waitMs = mainCaller ? MAIN_THREAD_ATTACH_WAIT_MS : ATTACH_WAIT_MS;
        long startedMs = android.os.SystemClock.uptimeMillis();
        boolean finished;
        try {
            finished = latch.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            // 任务仍在 provider 线程上跑（它会自己 markBusy(-1)），这里只恢复中断。
            Thread.currentThread().interrupt();
            throw e;
        }
        long waitedMs = android.os.SystemClock.uptimeMillis() - startedMs;
        if (!finished) {
            // 主线程超时是"赶紧放手"，非主线程超时是"真死锁"——分开记，
            // 读日志时不用猜是谁把谁钉死的。
            Log.w(TAG, (mainCaller ? "provider attach gave up on main thread: "
                    : "provider attach timeout: ")
                    + thread.getName() + " busy after " + waitedMs + "ms");
            throw new IllegalStateException("provider attach timeout: "
                    + thread.getName() + " busy");
        }
        if (waitedMs >= 1_000L) {
            Log.i(TAG, "provider attach waited " + waitedMs + "ms on "
                    + thread.getName() + (mainCaller ? " (main thread)" : ""));
        }
    }

    /**
     * 在"provider 线程"语义下执行：置重入标记、执行、清除。
     *
     * <p>标记是嵌套调用的唯一判据（见 {@link #runOnProviderThread}）。post 路径与
     * 就地执行路径共用这里，保证两条路径的标记行为一致。</p>
     */
    static void runMarked(Runnable task) {
        ON_PROVIDER_THREAD.set(Boolean.TRUE);
        try {
            task.run();
        } finally {
            ON_PROVIDER_THREAD.remove();
        }
    }

    /**
     * 取一条 provider 线程。
     *
     * <p><b>必须按"当前是否有人在跑任务"来选，不能用 {@code Looper.getQueue().isPolling()}。</b>
     * isPolling 的含义是"正阻塞在 native 等下一条消息"，也就是<b>空闲</b>——所有空闲
     * 线程都返回 true，用它做判据会让选择恒等于列表首项，轮转完全失效（曾导致
     * 第二次 provider 初始化直接撞上被占住的 mm-provider-0 而超时）。</p>
     *
     * <p>这里自己维护占用计数：全空闲取轮转位（分散历史负载），全忙也轮转
     * （至少不在同一条上排队等死）。</p>
     */
    static android.os.HandlerThread pickProviderThread() {
        synchronized (CloneStubProvider.class) {
            if (PROVIDER_THREADS.isEmpty()) {
                for (int i = 0; i < PROVIDER_THREAD_COUNT; i++) {
                    android.os.HandlerThread created =
                            new android.os.HandlerThread("mm-provider-" + i);
                    created.start();
                    PROVIDER_THREADS.add(created);
                    BUSY.add(0);
                }
            }
            int n = PROVIDER_THREADS.size();
            for (int k = 0; k < n; k++) {
                int idx = (sNextThread + k) % n;
                if (BUSY.get(idx) == 0) {
                    sNextThread = (idx + 1) % n;
                    return PROVIDER_THREADS.get(idx);
                }
            }
            // 全忙：仍按下标轮转，分散等待。
            int idx = sNextThread % n;
            sNextThread = (idx + 1) % n;
            return PROVIDER_THREADS.get(idx);
        }
    }

    private static int sNextThread;

    /** 每条 provider 线程当前排队的任务数（自行维护，理由见 pickProviderThread）。 */
    private static final java.util.List<Integer> BUSY = new java.util.ArrayList<>();

    private static void markBusy(android.os.HandlerThread t, int delta) {
        synchronized (CloneStubProvider.class) {
            int i = PROVIDER_THREADS.indexOf(t);
            if (i >= 0 && i < BUSY.size()) {
                int v = BUSY.get(i) + delta;
                BUSY.set(i, v < 0 ? 0 : v);
            }
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        ContentProvider p = resolve(uri);
        return p != null ? p.query(realUri(uri), projection, selection, selectionArgs, sortOrder)
                : null;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, Bundle queryArgs,
                        CancellationSignal cancellationSignal) {
        ContentProvider p = resolve(uri);
        return p != null ? p.query(realUri(uri), projection, queryArgs, cancellationSignal) : null;
    }

    @Override
    public String getType(Uri uri) {
        ContentProvider p = resolve(uri);
        return p != null ? p.getType(realUri(uri)) : null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        ContentProvider p = resolve(uri);
        return p != null ? p.insert(realUri(uri), values) : null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        ContentProvider p = resolve(uri);
        return p != null ? p.delete(realUri(uri), selection, selectionArgs) : 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        ContentProvider p = resolve(uri);
        return p != null ? p.update(realUri(uri), values, selection, selectionArgs) : 0;
    }

    @Override
    public String[] getStreamTypes(Uri uri, String mimeTypeFilter) {
        ContentProvider p = resolve(uri);
        return p != null ? p.getStreamTypes(realUri(uri), mimeTypeFilter) : null;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        ContentProvider p = resolve(uri);
        if (p == null) {
            throw new FileNotFoundException("no target provider for " + uri);
        }
        return p.openFile(realUri(uri), mode);
    }

    @Override
    public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
        ContentProvider p = resolve(uri);
        if (p == null) {
            throw new FileNotFoundException("no target provider for " + uri);
        }
        return p.openAssetFile(realUri(uri), mode);
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        String stub = stubAuthority();
        ContentProvider p = ProviderRegistry.getByStub(stub);
        if (p == null) {
            // 无 URI 入参，只能靠改写记录反查真实 authority 再按需实例化。
            String real = ProviderRegistry.realAuthorityForStub(stub);
            p = resolveAuthority(real);
            if (p == null && real != null) {
                Log.w(TAG, "provider call unresolved: " + method + " -> " + real);
            }
        }
        return p != null ? p.call(method, arg, extras) : null;
    }

    private String stubAuthority() {
        // 首选 attachInfo 捕获的清单 authority——不依赖类名尾缀数字，
        // 对任意实例（含非 StubN 命名）都正确。
        String captured = mStubAuthority;
        if (captured != null) {
            return captured;
        }
        int slot = 0;
        try {
            slot = Integer.parseInt(getClass().getSimpleName().replaceAll("\\D", ""));
        } catch (Throwable ignored) {
        }
        android.content.Context ctx = getContext();
        String host = ctx != null && ctx.getPackageName() != null
                ? ctx.getPackageName() : "com.minimundo.next";
        return host + ProviderRegistry.STUB_SUFFIX + slot;
    }

    @Override
    public boolean refresh(Uri uri, Bundle extras, CancellationSignal cancellationSignal) {
        ContentProvider p = resolve(uri);
        return p != null && p.refresh(realUri(uri), extras, cancellationSignal);
    }

    public static class Stub1 extends CloneStubProvider {
    }

    public static class Stub2 extends CloneStubProvider {
    }

    public static class Stub3 extends CloneStubProvider {
    }

    public static class Stub4 extends CloneStubProvider {
    }

    public static class Stub5 extends CloneStubProvider {
    }

    public static class Stub6 extends CloneStubProvider {
    }

    public static class Stub7 extends CloneStubProvider {
    }

    public static class Stub8 extends CloneStubProvider {
    }
}
