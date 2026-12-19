package com.minimundo.next.clone;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.Service;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.util.Log;

import com.minimundo.next.core.Engine;

/**
 * 克隆 Instrumentation：接管 Activity 生命周期装配。
 *
 * <p>真正的"偷梁换柱"发生在 {@link LaunchActivityBridge}（事务层换 Intent/Info），
 * 系统据此会用目标的 LoadedApk 建好 Resources、主题和 baseContext。Instrumentation
 * 这一层只做两件收尾：</p>
 * <ul>
 *   <li>兜底替换：万一事务交换没成，newActivity 收到的是 stub 类名，这里改回真实
 *       目标类，保证至少能把目标类实例化出来；</li>
 *   <li>身份修正：目标 Activity 建好后，把它的 Context 身份改写成宿主包名
 *       （见 {@link ContextIdentity}），否则 AppOps/ContentResolver 会认为宿主在冒充。</li>
 * </ul>
 *
 * <p>所有调用都转发给原 Instrumentation，避免覆盖 ROM 自定义行为。</p>
 */
public final class CloneInstrumentation extends Instrumentation {

    private static final String TAG = "MiniMundo";

    /** 优先由系统 Instrumentation 实例化，保留 AppComponentFactory 的标准时序。 */
    private static final boolean PREFER_FRAMEWORK_NEW_APPLICATION = true;

    private final Instrumentation delegate;

    /**
     * 正在 {@link ApkLoader#finish} 内装载的句柄。{@link CloneRuntime#loaded()}
     * 要等 finish 返回才赋值，而 makeApplication 就在 finish 内部，
     * newApplication 拿不到 sLoaded，导致 Application 的 base context 包装
     * 永远跳过。装载期间用这个字段兜底。
     */
    private static volatile ApkLoader.Loaded sPending;

    /** activity class origin 诊断去重（类名 → 已打印）。 */
    private static final java.util.Set<String> sOriginLogged =
            java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    static void setPending(ApkLoader.Loaded loaded) {
        sPending = loaded;
    }

    static void clearPending() {
        sPending = null;
    }

    /**
     * 装载期（{@link ApkLoader#finish} 内、makeApplication 尚未返回）的目标句柄。
     *
     * <p>{@link CloneRuntime#loaded()} 要等 finish 返回才有值，而目标的
     * Application 构造函数 / attachBaseContext 里就可能查自己的 ContentProvider。
     * 占坑壳按需实例化 provider 时若只看 CloneRuntime，会把这类 authority
     * 判成"无句柄"直接拉黑（CREATE_FAILED），目标之后每次重试都拿 null，
     * 启动永远停在 loading。这里把装载中的句柄暴露出去。</p>
     */
    static ApkLoader.Loaded pendingLoaded() {
        return sPending;
    }

    /** 目标句柄惰性取：装载期用 pending，装载完用 CloneRuntime 的正式句柄。 */
    private ApkLoader.Loaded loaded() {
        ApkLoader.Loaded pending = sPending;
        return pending != null ? pending : CloneRuntime.loaded();
    }

    public CloneInstrumentation(Instrumentation delegate) {
        this.delegate = delegate;
    }

    /**
     * 被包装的系统 Instrumentation。
     *
     * <p>装载目标 Application 时要把 {@code ActivityThread.mInstrumentation}
     * 临时换回它：参考实现全程不替换 mInstrumentation，目标的
     * {@code attachBaseContext} 因此运行在纯框架调用栈上（
     * {@code LoadedApk.makeApplication -> Instrumentation.newApplication ->
     * AppComponentFactory.instantiateApplication -> Application.attach}）。
     * 我们的 {@code CloneInstrumentation} 帧出现在栈上会被加固壳的栈扫描
     * 判为二次打包。</p>
     */
    Instrumentation delegate() {
        return delegate;
    }

    /**
     * 在目标 ClassLoader 上先加载 Application 类，再交给系统实例化。
     *
     * <p>这样壳类的 static 初始化与 JNI_OnLoad 发生在目标 CL 栈上，ART 的
     * FindClass 能正确解析宿主类；随后 newInstance + attach 走标准时序。</p>
     */
    @Override
    public Application newApplication(ClassLoader cl, String className, Context context)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        ApkLoader.Loaded loaded = loaded();
        if (loaded != null && className != null && loaded.targetPackage != null) {
            // 保留框架实例化/AppComponentFactory，但 base 从第一次 attach 起就是沙箱
            // Context；fixToHost 修正的是系统-facing 身份，不改变目标包名。
            Context base = wrapContext(context, loaded);
            if (PREFER_FRAMEWORK_NEW_APPLICATION && delegate != null && base != null) {
                try {
                    Log.i(TAG, "newApplication via framework: " + className
                            + " base=" + base.getClass().getName());
                    Application app = delegate.newApplication(cl, className, base);
                    Log.i(TAG, "application attached (framework): " + className);
                    return app;
                } catch (Throwable t) {
                    Log.w(TAG, "framework newApplication failed, fallback to manual", t);
                }
            }
            // 框架实例化失败时手动构造，仍使用同一沙箱 base，避免重试改变目录语义。
            Log.i(TAG, "newApplication " + className + " base="
                    + (base == null ? "null" : base.getClass().getName())
                    + (base == context ? " (raw)" : " (wrapped)"));
            try {
                Class<?> cls = cl.loadClass(className);
                Log.i(TAG, "application class loaded: " + className);
                // 拆开 log：构造与 attachBaseContext 是两段完全不同的目标代码
                // （构造=壳类静态初始化/JNI_OnLoad，attach=加固库业务初始化）。
                // 原生崩溃只会留下最后一条阶段日志，拆开才能判断死在哪一段。
                Application app = (Application) cls.newInstance();
                Log.i(TAG, "application instantiated: " + className);
                java.lang.reflect.Method attach =
                        Reflect.findMethod(cls, "attach", Context.class);
                if (attach == null) {
                    Log.w(TAG, "application attach not found, use Instrumentation");
                    app = Instrumentation.newApplication(cls, base);
                } else {
                    attach.invoke(app, base);
                }
                Log.i(TAG, "application attached: " + className);
                return app;
            } catch (ClassNotFoundException | InstantiationException
                    | IllegalAccessException e) {
                throw e;
            } catch (Throwable t) {
                Log.w(TAG, "newApplication preload-hook path failed, fallback", t);
            }
        }
        return delegate.newApplication(cl, className, wrapContext(context, loaded));
    }

    private static Context wrapContext(Context context, ApkLoader.Loaded loaded) {
        if (context == null || loaded == null) {
            return context;
        }
        if (context instanceof CloneContext) {
            return context;
        }
        Context host = Engine.context();
        if (host == null) {
            Log.w(TAG, "application base not wrapped: host context unavailable");
            return context;
        }
        try {
            Context wrapped = new CloneContext(context, host, loaded.loadedApk, null,
                    loaded.pluginContext != null
                            ? loaded.pluginContext.getResources() : null);
            // 身份修正必须早于 attachBaseContext：加固/注入类应用的原生 init
            // 会经 Context 调系统服务（Settings/AppOps 等）。此时 ContextImpl
            // 还是"目标包名 + 宿主 uid"，对端 checkPackage 直接抛
            // SecurityException；原生层若不检查 Java 异常、继续用空返回值，
            // 就会在 fault addr 0x0 处原生崩溃（aurora/EPIC 现场）。
            ContextIdentity.fixToHost(wrapped, host.getPackageName());
            return wrapped;
        } catch (Throwable t) {
            Log.w(TAG, "wrap application base context failed", t);
            return context;
        }
    }

    /**
     * Activity 启动的最后一跳拦截（A14 现场必需）。
     *
     * <p>{@code Instrumentation.execStartActivity} 是隐藏 API：公开 SDK 看不到
     * 它，因此这里不写 {@code @Override}，只声明同签名方法——运行期父类存在
     * 该方法时 JVM 按描述符自然分派到本实现，编译期则不绑定具体 SDK。转发
     * 仍调用 delegate 的真实隐藏实现（反射查找，结果由 {@link Reflect} 缓存），
     * 保持与系统完全一致的 binder 调用语义。</p>
     */
    public Instrumentation.ActivityResult execStartActivity(Context who,
            android.os.IBinder contextThread, android.os.IBinder token, Activity target,
            Intent intent, int requestCode, Bundle options) {
        return invokeDelegate("execStartActivity",
                new Class<?>[]{Context.class, android.os.IBinder.class, android.os.IBinder.class,
                        Activity.class, Intent.class, int.class, Bundle.class},
                who, contextThread, token, target, redirectLaunchIntent(intent),
                requestCode, options);
    }

    public Instrumentation.ActivityResult execStartActivity(Context who,
            android.os.IBinder contextThread, android.os.IBinder token, String targetPkg,
            Intent intent, int requestCode, Bundle options) {
        return invokeDelegate("execStartActivity",
                new Class<?>[]{Context.class, android.os.IBinder.class, android.os.IBinder.class,
                        String.class, Intent.class, int.class, Bundle.class},
                who, contextThread, token, targetPkg, redirectLaunchIntent(intent),
                requestCode, options);
    }

    public Instrumentation.ActivityResult execStartActivity(Context who,
            android.os.IBinder contextThread, android.os.IBinder token, String targetPkg,
            Intent intent, int requestCode, Bundle options, android.os.UserHandle user) {
        return invokeDelegate("execStartActivity",
                new Class<?>[]{Context.class, android.os.IBinder.class, android.os.IBinder.class,
                        String.class, Intent.class, int.class, Bundle.class,
                        android.os.UserHandle.class},
                who, contextThread, token, targetPkg, redirectLaunchIntent(intent),
                requestCode, options, user);
    }

    /**
     * 反射转发到 delegate 的隐藏实现。找不到方法说明当前 ROM 的签名与三个
     * 已知变体都不同：记录日志并返回 null（系统对普通启动的返回值也是 null），
     * 绝不在拦截层抛异常打断目标启动。
     */
    private Instrumentation.ActivityResult invokeDelegate(String name, Class<?>[] types,
            Object... args) {
        java.lang.reflect.Method method = Reflect.findMethod(
                Instrumentation.class, name, types);
        if (method == null) {
            Log.w(TAG, "Instrumentation." + name + " signature unavailable");
            return null;
        }
        try {
            return (Instrumentation.ActivityResult) method.invoke(delegate, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new RuntimeException(cause);
        } catch (Throwable t) {
            Log.w(TAG, "Instrumentation." + name + " forward failed", t);
            return null;
        }
    }

    /** 目标 Activity 的 Intent 换成占坑壳；其余原样返回，避免误伤宿主自身跳转。 */
    private Intent redirectLaunchIntent(Intent intent) {
        try {
            if (intent == null || !CloneConfig.enabled()) {
                return intent;
            }
            if (IntentRedirector.isStubIntent(intent)) {
                return intent;
            }
            android.content.ComponentName cn = intent.getComponent();
            if (cn == null || !cn.getPackageName().equals(CloneConfig.target())) {
                return intent;
            }
            Context host = Engine.context();
            Intent stub = host != null ? IntentRedirector.redirectIfActivity(host, intent) : null;
            if (stub == null) {
                // 走到这里说明组件属目标包但不在目标 Activity 表里。它最终会被
                // AMS 以"未导出组件 / 未声明组件"拒绝并 FATAL，留下这行就能在
                // 现场直接区分"我们漏跳"和"目标没这个 Activity"。
                Log.w(TAG, "execStartActivity unredirected target component: "
                        + cn.flattenToShortString() + " (host=" + (host != null) + ")");
                return intent;
            }
            Log.i(TAG, "execStartActivity redirect: " + cn.flattenToShortString()
                    + " -> " + stub.getComponent().getClassName());
            CloneConfig.noteTargetActivityStart();
            return stub;
        } catch (Throwable t) {
            Log.w(TAG, "execStartActivity redirect failed", t);
            return intent;
        }
    }

    @Override
    public Activity newActivity(ClassLoader cl, String className, Intent intent)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        // 事务交换成功的正常路径：className 已是目标类、cl 已是目标 ClassLoader。
        // 这里只处理"漏网"的 stub 类名。
        ApkLoader.Loaded loaded = loaded();
        if (loaded != null && intent != null && IntentRedirector.isStubIntent(intent)) {
            // 事务桥已经判过"自退出循环/上个目标的残留启动"：这两个标记的 launch
            // item 没换绑 ActivityInfo（theme/sourceDir 还是宿主壳的），此时再按
            // real intent 直接实例化目标，目标会用宿主的空 resource 表去 inflate
            // 自己的布局——`No package ID 7f found` -> InflateException 崩在
            // onCreate。交给壳自己实例化，走失败页。
            if (intent.getBooleanExtra(IntentRedirector.EXTRA_LAUNCH_THROTTLED, false)
                    || intent.getBooleanExtra(IntentRedirector.EXTRA_LAUNCH_STALE, false)) {
                Log.w(TAG, "flagged launch kept on stub: "
                        + (intent.getBooleanExtra(IntentRedirector.EXTRA_LAUNCH_THROTTLED, false)
                                ? "throttled" : "stale"));
                return delegate.newActivity(cl, className, intent);
            }
            Intent real = IntentRedirector.extractRealIntent(intent);
            if (real != null && real.getComponent() != null) {
                // 目标切换后的残留启动：real 指向旧目标，当前 classloader 里
                // 没有它的类，实例化只会 ClassNotFoundException。让壳自身
                // 实例化（失败页说明原因），生命周期照常收尾。
                String realPkg = real.getComponent().getPackageName();
                if (!loaded.targetPackage.equals(realPkg)) {
                    Log.w(TAG, "stale launch (loaded=" + loaded.targetPackage + "): "
                            + realPkg);
                    return delegate.newActivity(cl, className, intent);
                }
                String target = real.getComponent().getClassName();
                Log.w(TAG, "bridge missed, instantiating target directly: " + target);
                return delegate.newActivity(loaded.classLoader, target, real);
            }
        }
        return delegate.newActivity(cl, className, intent);
    }

    @Override
    public void callActivityOnCreate(Activity activity, Bundle icicle) {
        ApkLoader.Loaded loaded = loaded();
        if (loaded != null && isTargetActivity(activity, loaded)) {
            logActivityOrigin(activity, loaded);
            // 外部存储身份：目标 Activity 的外部目录方法转到宿主上下文（见 CloneContext），
            // 修 StorageManagerService 的 "does not contain calling package" 越权拒绝。
            Context host = Engine.context();
            if (host != null) {
                try {
                    Reflect.set(activity, "mBase", new CloneContext(
                            activity.getBaseContext(), host, loaded.loadedApk, activity,
                            loaded.pluginContext != null
                                    ? loaded.pluginContext.getResources() : null));
                } catch (Throwable t) {
                    Log.w(TAG, "wrap activity base context failed", t);
                }
            }
            // 目标 ActivityInfo 应用——占坑 manifest 丢失目标的 theme/
            // screenOrientation/softInputMode，在这里全部还原到运行实例。
            // AppCompat 系 onCreate 校验 theme 属性（"You need to use a
            // Theme.AppCompat theme" 必崩）；横竖屏/软键盘模式由清单声明。
            boolean targetThemeApplied = applyTargetActivityInfo(activity, loaded);
            // LayoutInflater 换绑——PhoneWindow 在 attach 阶段按壳上下文
            // 创建 mLayoutInflater，mBase 换绑后旧引用留存，getLayoutInflater
            // .inflate(resId) 仍查宿主 Resources → NotFoundException
            // （"No package ID 7f found"）。cloneInContext 保留 Factory2/
            // mPrivateFactory 与 PhoneLayoutInflater 前缀表。
            rebindWindowInflater(activity, host, loaded, targetThemeApplied);
            ContextIdentity.fixToHost(activity, loaded.hostPackage);
            // onCreate 前 extras classloader 兜底——后台线程读取 intent extra 时若
            // classloader 未指目标（launch swap 之外构造的 intent、AMS 派发的
            // 广播/结果 Intent），Bundle.getParcelableArrayList 用 BootClassLoader
            // 反序列化目标自有 Parcelable 必炸。三重兜底的最后一道。
            try {
                activity.getIntent().setExtrasClassLoader(loaded.classLoader);
                // savedInstanceState 的 classloader 同步——Bundle 的
                // LazyValue 首次 unparcel 时固化 classloader 为 final，之后再
                // setClassLoader 无效（Fragment 状态会 ClassNotFoundException）。
                // icicle 里
                // 的目标自有 Parcelable/Serializable 同样需要目标 CL。
                if (icicle != null) {
                    icicle.setClassLoader(loaded.classLoader);
                }
            } catch (Throwable ignored) {
            }
            // 禁用 Autofill——目标表单聚焦时 AutofillManager 的同步
            // fill 请求 SyncResultReceiver.wait 等 5 秒超时（日志 5095ms ≈
            // 5000ms），是登录页 ANR 的直接构成。disableAutofill 让目标
            // 不再发起请求（@hide API，反射调）；session 激活期调用会抛
            // IllegalStateException，吞掉。
            try {
                android.view.autofill.AutofillManager afm = activity.getSystemService(
                        android.view.autofill.AutofillManager.class);
                if (afm != null) {
                    java.lang.reflect.Method dis = afm.getClass()
                            .getMethod("disableAutofill");
                    dis.invoke(afm);
                }
            } catch (Throwable ignored) {
            }
        }
        // 目标 onCreate 期间是否发起过真启动：ExceptionProbe 的防误伤闸
        // （闪屏页正常 finish 前必然转跳下一页）。
        int startsBefore = CloneConfig.targetActivityStarts();
        com.minimundo.next.core.LogCapture.event("activity-onCreate-begin "
                + activity.getClass().getName() + " app=" + activity.getApplication());
        forwardLifecycle(activity, "onCreate",
                () -> delegate.callActivityOnCreate(activity, icicle));
        com.minimundo.next.core.LogCapture.event("activity-onCreate-end "
                + activity.getClass().getName()
                + " finishing=" + activity.isFinishing());
        ApkLoader.Loaded after = loaded();
        if (after != null && isTargetActivity(activity, after)) {
            // onCreate 结束后的形态：decor 是否已建、是否已被要求结束、是否
            // 任务根。目标"建好即被销毁"时，这三项能直接区分三种成因——
            // 自己 finish（isFinishing=true）、没走 setContentView（decor=false）、
            // 被当成重复实例（taskRoot=false，常见于 launcher 的去重守卫）。
            Log.i(TAG, "activity created: " + activity.getClass().getName()
                    + " decor=" + (Reflect.get(activity.getWindow(), "mDecor") != null)
                    + " finishing=" + activity.isFinishing()
                    + " taskRoot=" + activity.isTaskRoot()
                    + " taskId=" + activity.getTaskId()
                    + " theme=" + Reflect.get(activity, "mThemeResource"));
            if (activity.isFinishing()
                    && CloneConfig.targetActivityStarts() == startsBefore) {
                ExceptionProbe.probeSilentFinish(activity);
            }
        }
    }

    @Override
    public void callActivityOnDestroy(Activity activity) {
        ApkLoader.Loaded loaded = loaded();
        if (loaded != null && isTargetActivity(activity, loaded)) {
            Log.i(TAG, "callActivityOnDestroy: " + activity.getClass().getName()
                    + " finishing=" + activity.isFinishing());
        }
        forwardLifecycle(activity, "onDestroy", () -> delegate.callActivityOnDestroy(activity));
    }

    /**
     * 目标 Activity 是否真正走到 onResume。
     *
     * <p>黑屏/一直转圈的现场里，日志上只有 "add activity client record"，
     * 没有 DecorView/VRI——说明 Activity 建出来但没 resume，窗口没挂载。
     * 这一行用于把"目标自身在 onCreate 里卡住/自行 finish"与"框架没下发
     * resume"区分开。</p>
     */
    @Override
    public void callActivityOnResume(Activity activity) {
        ApkLoader.Loaded loaded = loaded();
        if (loaded != null && isTargetActivity(activity, loaded)) {
            Log.i(TAG, "callActivityOnResume: " + activity.getClass().getName()
                    + " decor=" + (Reflect.get(activity.getWindow(), "mDecor") != null)
                    + " finishing=" + activity.isFinishing());
        }
        forwardLifecycle(activity, "onResume", () -> delegate.callActivityOnResume(activity));
    }

    /** 生命周期转发用的最小函数式接口（避免为每个回调写重复的 try/catch）。 */
    private interface LifecycleCall {
        void run();
    }

    /**
     * 生命周期转发：目标 Activity 的壳实现可能整段接管生命周期而不调
     * {@code super.onCreate/onStart/...}——框架在 {@code performXxx} 之后检查
     * {@code Activity.mCalled}，为 false 就抛 {@code SuperNotCalledException}
     * 直接杀进程（greenpoint/mc10086 现场：{@code StartPageActivity} 每 5ms
     * 闪退一次）。这里对目标 Activity 补 {@code mCalled}，让壳自己接管的生命
     * 周期能继续走下去；宿主 Activity 保持框架原语义（该崩就崩）。
     */
    private void forwardLifecycle(Activity activity, String stage, LifecycleCall call) {
        ApkLoader.Loaded loaded = loaded();
        boolean target = loaded != null && isTargetActivity(activity, loaded);
        long started = target ? com.minimundo.next.core.Perf.mark() : 0;
        try {
            call.run();
        } catch (RuntimeException bypass) {
            // android.util.SuperNotCalledException 是 @hide 类，公共 android.jar
            // 里没有（R8 会报 Missing class），按类名匹配，运行期在真机存在。
            if (!target || !LifecycleGuard.isSuperNotCalled(bypass)) {
                com.minimundo.next.core.LogCapture.event("lifecycle-throw " + stage
                        + " " + activity.getClass().getName()
                        + " root=" + com.minimundo.next.core.CrashGuard.rootOf(bypass));
                throw bypass;
            }
            Log.w(TAG, LifecycleGuard.skipMessage(activity.getClass().getName(), stage,
                    "threw SuperNotCalledException"));
        }
        if (target) {
            long ms = (com.minimundo.next.core.Perf.mark() - started) / 1_000_000L;
            if (ms >= 300) {
                // 生命周期里目标做了重活（inflate、SDK 初始化、同步网络）时，
                // 卡顿归因到"目标自己的回调"而不是我们的转发。
                Log.w(TAG, "slow lifecycle: " + activity.getClass().getName() + "." + stage
                        + " " + ms + "ms");
            }
            markCalled(activity, stage);
        }
    }

    /** {@code Activity.mCalled} 未置位时补 true，并记录跳过的是哪个阶段。 */
    private static void markCalled(Activity activity, String stage) {
        try {
            boolean called = Boolean.TRUE.equals(Reflect.get(activity, "mCalled"));
            if (!LifecycleGuard.shouldForce(true, called, stage)) {
                return;
            }
            if (Reflect.set(activity, "mCalled", Boolean.TRUE)) {
                Log.w(TAG, LifecycleGuard.skipMessage(activity.getClass().getName(), stage,
                        "did not call super, mCalled forced"));
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void callActivityOnStart(Activity activity) {
        forwardLifecycle(activity, "onStart", () -> delegate.callActivityOnStart(activity));
    }

    @Override
    public void callActivityOnRestart(Activity activity) {
        forwardLifecycle(activity, "onRestart", () -> delegate.callActivityOnRestart(activity));
    }

    @Override
    public void callActivityOnPause(Activity activity) {
        forwardLifecycle(activity, "onPause", () -> delegate.callActivityOnPause(activity));
    }

    @Override
    public void callActivityOnStop(Activity activity) {
        forwardLifecycle(activity, "onStop", () -> delegate.callActivityOnStop(activity));
    }

    @Override
    public void callActivityOnPostCreate(Activity activity, Bundle icicle) {
        forwardLifecycle(activity, "onPostCreate",
                () -> delegate.callActivityOnPostCreate(activity, icicle));
    }

    @Override
    public void callActivityOnNewIntent(Activity activity, Intent intent) {
        forwardLifecycle(activity, "onNewIntent",
                () -> delegate.callActivityOnNewIntent(activity, intent));
    }

    @Override
    public void callActivityOnRestoreInstanceState(Activity activity, Bundle state) {
        forwardLifecycle(activity, "onRestoreInstanceState",
                () -> delegate.callActivityOnRestoreInstanceState(activity, state));
    }

    private ActivityInfo targetActivityInfo(Activity activity, ApkLoader.Loaded loaded) {
        try {
            Intent real = IntentRedirector.extractRealIntent(activity.getIntent());
            android.content.ComponentName cn = real != null ? real.getComponent() : null;
            if (cn == null) {
                return null;
            }
            return TargetActivities.info(cn.getClassName());
        } catch (Throwable t) {
            Log.w(TAG, "resolve target activity info failed", t);
        }
        return null;
    }

    private boolean applyTargetActivityInfo(Activity activity, ApkLoader.Loaded loaded) {
        // 主题/朝向/软键盘还原失败不应中断启动：兜底路径下资源表可能缺目标
        // apk，setTheme(目标 id) 抛 NotFoundException；吞掉后 AppCompat 的
        // 主题校验由 CloneContext 的目标主题路由兜住。
        boolean themeApplied = false;
        try {
            ActivityInfo ai = targetActivityInfo(activity, loaded);
            if (ai != null) {
                int theme = ai.theme != 0 ? ai.theme : applicationTheme(loaded);
                if (theme != 0) {
                    // 单独网住 setTheme：失败时后面的主题兜底仍要执行，否则
                    // 可能留下空主题（见 ensureUsableTheme）。setTheme 只记
                    // id 不解析，必须额外确认资源表里有这条 style：宿主资源
                    // 表缺目标 apk 时它会"成功"但什么也不生效。
                    try {
                        activity.setTheme(theme);
                        themeApplied = styleResolves(activity, theme);
                    } catch (Throwable t) {
                        Log.w(TAG, "apply target theme failed: 0x"
                                + Integer.toHexString(theme), t);
                    }
                }
                if (ai.screenOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                    activity.setRequestedOrientation(ai.screenOrientation);
                }
                if (ai.softInputMode != 0 && activity.getWindow() != null) {
                    activity.getWindow().setSoftInputMode(ai.softInputMode);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "apply target activity info failed", t);
        }
        ensureUsableTheme(activity);
        return themeApplied;
    }

    /**
     * 主题 id 在 Activity 当前资源表里是否真能解析成 style。宿主资源表不含目标
     * apk 时返回 false——此时只能走 CloneContext 里按目标资源建的主题。
     */
    private static boolean styleResolves(Activity activity, int themeResId) {
        try {
            String type = activity.getResources().getResourceTypeName(themeResId);
            return "style".equals(type);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 目标 Application 级 theme（LoadedApk.mApplicationInfo.theme，读不到按 0）。 */
    private static int applicationTheme(ApkLoader.Loaded loaded) {
        try {
            Object info = Reflect.get(loaded.loadedApk, "mApplicationInfo");
            if (info instanceof android.content.pm.ApplicationInfo) {
                return ((android.content.pm.ApplicationInfo) info).theme;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /**
     * 空主题兜底：DecorView 装配窗口装饰时按 {@code ?android:attr/...}
     * 解析框架属性，空主题（InheritanceMap=[]）会抛
     * {@code UnsupportedOperationException: Failed to resolve attribute}
     * 直接 FATAL（com.dv.adm 的 screen_simple_overlay_action_mode 崩溃）。
     * 目标未声明 theme、或目标 theme id 在宿主资源表里解析失败时，这里垫一层
     * 系统默认主题，保证框架属性总有值；已生效的目标主题不受影响。
     */
    private static void ensureUsableTheme(Activity activity) {
        try {
            android.util.TypedValue tv = new android.util.TypedValue();
            if (activity.getTheme().resolveAttribute(
                    android.R.attr.windowContentOverlay, tv, true)) {
                return;
            }
            Log.w(TAG, "activity theme has no framework values, seeding device default");
            activity.setTheme(android.R.style.Theme_DeviceDefault_Light_DarkActionBar);
        } catch (Throwable t) {
            Log.w(TAG, "ensure usable theme failed", t);
        }
    }

    private void rebindWindowInflater(Activity activity, Context host,
            ApkLoader.Loaded loaded, boolean targetThemeApplied) {
        try {
            android.view.Window window = activity.getWindow();
            if (window == null) {
                return;
            }
            // 读字段而不是调 getLayoutInflater()：Honor 的 HwPhoneWindow 覆写了
            // 取 inflater 的路径并会顺带 installDecor，而目标紧接着的
            // requestWindowFeature 一旦看到 mContentParent 非空就抛
            // "requestFeature() must be called before adding content"
            // （com.bly.dkplat GuideActivity 现场）。字段为空的时机说明 decor
            // 还没装配，等 installDecor 时框架会用已经换过 mBase 的 Activity
            // 现造 inflater，本就不需要换绑。
            Object existing = Reflect.get(window, "mLayoutInflater");
            if (!(existing instanceof android.view.LayoutInflater)) {
                return;
            }
            android.view.LayoutInflater origin = (android.view.LayoutInflater) existing;
            // base 用 Activity 本身（而非它的 base context）：DecorView 装配
            // 框架布局时 LayoutInflater 的 context 就是这里，主题必须取到
            // Activity 刚应用的目标主题，否则落到 base ContextImpl 的空主题，
            // ?android:attr/windowContentOverlay 解析失败直接 FATAL。同时带上
            // 目标 Resources，目标自有布局 resId 才查得到。
            CloneContext cloneCtx = new CloneContext(activity,
                    host, loaded.loadedApk, activity,
                    loaded.pluginContext != null
                            ? loaded.pluginContext.getResources() : null);
            // 目标主题已应用到 Activity：视图装配的主题必须与原生一致（就是
            // Activity 自己的主题）。dv.adm 的 Main 实测因 inflater 自建主题
            // 缺 Activity 声明的 attr，布局膨胀中途抛异常被目标
            // catch(Throwable){finish()} 吞掉、秒退。
            cloneCtx.preferBaseTheme(targetThemeApplied);
            android.view.LayoutInflater rebound = origin.cloneInContext(cloneCtx);
            if (rebound != null && !Reflect.set(window, "mLayoutInflater", rebound)) {
                Log.w(TAG, "window inflater rebind failed: field not found");
            }
        } catch (Throwable t) {
            Log.w(TAG, "window inflater rebind failed", t);
        }
    }

    /**
     * 目标 Activity 类来源诊断（每个类只打一次）。
     *
     * <p>加固壳（greenpoint / 乐固等）把真实组件类放在自身解密 ClassLoader
     * 里，外层 apk 只留占位实现；占位类 onCreate 不调 super，框架会抛
     * {@code SuperNotCalledException}（greenpoint 现场：
     * {@code com.mc10086.cmcc.base.StartPageActivity}）。这里记录类来自哪个
     * dex、装载它的 loader 与装载期捕获/当前生效 loader 的关系，用于区分
     * "实例化到占位类" 与 "壳拦了 onCreate"。</p>
     */
    private static void logActivityOrigin(Activity activity, ApkLoader.Loaded loaded) {
        try {
            Class<?> c = activity.getClass();
            if (!sOriginLogged.add(c.getName())) {
                return;
            }
            ClassLoader cl = c.getClassLoader();
            Object live = loaded.loadedApk != null
                    ? Reflect.get(loaded.loadedApk, "mClassLoader") : null;
            String code = "?";
            try {
                java.security.ProtectionDomain pd = c.getProtectionDomain();
                java.security.CodeSource cs = pd != null ? pd.getCodeSource() : null;
                if (cs != null && cs.getLocation() != null) {
                    code = cs.getLocation().toString();
                }
            } catch (Throwable ignored) {
            }
            Log.i(TAG, "activity class origin: " + c.getName()
                    + " loader=" + cl
                    + " sameAsLoaded=" + (cl == loaded.classLoader)
                    + " liveLoader=" + live
                    + " liveIsLoaded=" + (live == loaded.classLoader)
                    + " codeSource=" + code);
        } catch (Throwable ignored) {
        }
    }

    private boolean isTargetActivity(Activity activity, ApkLoader.Loaded loaded) {        if (activity.getClass().getClassLoader() == loaded.classLoader) {
            return true;
        }
        // 加固包（如 com.aichat.app 的 StubApplication）：真实 Activity 类由目标
        // 自己的解密 ClassLoader 装载，与我们的 PathClassLoader 不同源。改按系统
        // 写回的组件包名判定，保证身份修正/外部存储修正不被漏掉。
        try {
            android.content.ComponentName cn = activity.getComponentName();
            if (cn != null && loaded.targetPackage.equals(cn.getPackageName())) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            return loaded.targetPackage.equals(activity.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }
}
