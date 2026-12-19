package com.minimundo.next.clone;

import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import dalvik.system.PathClassLoader;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import com.minimundo.next.core.Engine;
import com.minimundo.next.core.NetCompat;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * 目标 app 装载器：把一个已安装 app 拉进宿主进程，产出可用的 ClassLoader /
 * Resources / Application / 入口 ActivityInfo。
 *
 * <p>四步，和 Solo 的 ApkLoader 同构，但砍到只剩单目标必需项：</p>
 * <ol>
 *   <li>createPackageContext 拿到目标的 LoadedApk / ClassLoader / Resources；</li>
 *   <li>把 LoadedApk 的数据目录指向克隆沙箱，避免目标写脏宿主私有目录；</li>
 *   <li>置空目标的 networkSecurityConfig，防止它自己的 cleartext 策略拖垮宿主；</li>
 *   <li>手动 makeApplication + onCreate —— createPackageContext 不会替我们跑目标
 *       Application，而绝大多数 app 的初始化都压在 Application.onCreate 里。</li>
 * </ol>
 */
public final class ApkLoader {

    private static final String TAG = "MiniMundo";

    /**
     * 目标包真实 apk 路径快照（sourceDir / publicSourceDir）。
     *
     * <p>加固壳会在 attachBaseContext 里把 {@code ApplicationInfo.sourceDir} 改写成
     * 一个很深的伪路径（np.protect 形如
     * {@code /data/user/0/<pkg>/<乱码>/<乱码>/...}），目的是让 dump 工具读到不存在的
     * apk。这个对象同时被 ActivityThread 的 launch 事务复用，于是
     * {@code ResourcesManager.createResourcesForActivity} 会拿着伪路径去开 apk：原生
     * ziparchive 直接 open(2)，绕过 Java 层 IoRedirect，结果 permission denied /
     * I/O error → {@code createActivityContext} 返回 resources 为 null 的 ContextImpl
     * → {@code performLaunchActivity} 里 {@code appContext.getResources().addLoaders()}
     * NPE（API 34 line 4580）。壳改写的字段必须在每次交给框架前回写成真实路径。</p>
     */
    private static final class Paths {
        final String sourceDir;
        final String publicSourceDir;

        Paths(String sourceDir, String publicSourceDir) {
            this.sourceDir = sourceDir;
            this.publicSourceDir = publicSourceDir;
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, Paths> PRISTINE =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 最近一次打印的 nativeLibraryDir，用于压掉重复日志。 */
    private static volatile String lastLibDirLogged;

    private ApkLoader() {
    }

    /** 已装载目标的运行时句柄。 */
    public static final class Loaded {
        public final String hostPackage;
        public final String targetPackage;
        public final Context pluginContext;
        public final ClassLoader classLoader;
        public final Object loadedApk;
        public final Sandbox sandbox;
        public Application application;
        public Intent launcherIntent;
        public ActivityInfo launcherInfo;
        /** 未安装 APK 的本地清单；已安装目标为 null。 */
        public final VirtualPackageParser.VirtualManifest virtualManifest;
        /** className → ActivityInfo 缓存；只在装载进程内有效。 */
        private final java.util.concurrent.ConcurrentHashMap<String, ActivityInfo>
                activityInfoCache = new java.util.concurrent.ConcurrentHashMap<>();

        Loaded(String hostPackage, String targetPackage, Context pluginContext,
               ClassLoader classLoader, Object loadedApk, Sandbox sandbox) {
            this(hostPackage, targetPackage, pluginContext, classLoader, loadedApk, sandbox, null);
        }

        Loaded(String hostPackage, String targetPackage, Context pluginContext,
               ClassLoader classLoader, Object loadedApk, Sandbox sandbox,
               VirtualPackageParser.VirtualManifest virtualManifest) {
            this.hostPackage = hostPackage;
            this.targetPackage = targetPackage;
            this.pluginContext = pluginContext;
            this.classLoader = classLoader;
            this.loadedApk = loadedApk;
            this.sandbox = sandbox;
            this.virtualManifest = virtualManifest;
        }

        /** 解析任意目标组件的 ActivityInfo（供事务层替换用）。 */
        public ActivityInfo activityInfo(String className) throws Exception {
            if (className == null) {
                return null;
            }
            // 同一 Activity 反复启动（返回/回栈/通知重入）只查一次 PMS：
            // 进程存活期内清单条目不变，缓存实例可安全共用（启动事务只读它）。
            ActivityInfo cached = activityInfoCache.get(className);
            if (cached != null) {
                return cached;
            }
            if (virtualManifest != null) {
                ActivityInfo info = virtualManifest.activityMap.get(className);
                if (info != null) {
                    patchInfo(info);
                    activityInfoCache.put(className, info);
                }
                return info;
            }
            Intent probe = new Intent();
            probe.setClassName(targetPackage, className);
            ActivityInfo info = pluginContext.getPackageManager()
                    .getActivityInfo(probe.getComponent(), PackageManager.GET_META_DATA);
            if (info != null) {
                patchInfo(info);
                activityInfoCache.put(className, info);
            }
            return info;
        }

        /**
         * 把装载期改写过的 ApplicationInfo 字段搬到 PMS 新解析出的 ActivityInfo 上
         * （Mundo {@code yy0.d} 的等价物）。
         *
         * <p>PMS 返回的 ActivityInfo 自带一份**未改写**的 ApplicationInfo：dataDir
         * 指向真实目标 /data/user/0/&lt;pkg&gt;、nativeLibraryDir 指向 /data/app 原始解包
         * 目录、sourceDir 指向真实 apk。ActivityThread 收到换绑后的事务会用这份
         * ApplicationInfo 去建 LoadedApk（{@code getPackageInfoNoCheck}），于是
         * Activity 侧的 Resources/dataDir/nativeLibraryDir 与 Application 侧的沙箱
         * 路径分叉：文件读写要靠 IoRedirect 逐个兜、Activity 里 System.loadLibrary
         * 也从原始 lib 目录找，我们解到沙箱的 DSO（含 split/加固包自解密出的那份）
         * 根本不在链上。装载期的改写结果（{@link NativeLibs#install} 的
         * nativeLibraryDir、{@link #injectDataDir} 的 dataDir）必须随身带进换绑事务。</p>
         */
        void patchInfo(ActivityInfo info) {
            if (info == null) {
                return;
            }
            Object target = Reflect.get(loadedApk, "mApplicationInfo");
            if (!(target instanceof ApplicationInfo) || info.applicationInfo == null) {
                return;
            }
            ApplicationInfo dst = info.applicationInfo;
            ApplicationInfo src = (ApplicationInfo) target;
            if (dst == src) {
                // 同一实例时也要修：壳改写的 sourceDir 就在这上面。
                repairApkPaths(dst);
                return;
            }
            copyString(dst, src, "dataDir");
            copyString(dst, src, "deviceProtectedDataDir");
            copyString(dst, src, "credentialProtectedDataDir");
            copyString(dst, src, "sourceDir");
            copyString(dst, src, "publicSourceDir");
            copyString(dst, src, "nativeLibraryDir");
            copyString(dst, src, "nativeLibraryRootDir");
            copyString(dst, src, "processName");
            copyString(dst, src, "scanSourceDir");
            copyString(dst, src, "scanPublicSourceDir");
            copyStrings(dst, src, "splitSourceDirs");
            copyStrings(dst, src, "splitPublicSourceDirs");
            copyStrings(dst, src, "splitNames");
            // ABI 与共享库：加固壳（360 libjiagu / 梆梆 libZhidun）按
            // primaryCpuAbi 决定取 32 位还是 64 位载荷，字段缺失或与
            // nativeLibraryDir 错位就走异常分支。Mundo yy0.d 同样拷贝
            // primaryCpuAbi / sharedLibraryFiles（fz0.b / fz0.a）。
            copyString(dst, src, "primaryCpuAbi");
            copyStrings(dst, src, "sharedLibraryFiles");
            copyObject(dst, src, "sharedLibraryInfos");
            // classLoader/resources 是对象字段（Mundo fz0.b/c/d）；缺失即跳过。
            copyObject(dst, src, "classLoader");
            copyObject(dst, src, "resources");
            // 上面的拷贝会把壳改写的伪 sourceDir 一起带过来（src 与
            // mBoundApplication.appInfo 往往是同一对象），这里强制回写成真实路径：
            // 随后的 performLaunchActivity 会用它建 Activity 的 Resources。
            repairApkPaths(dst);
        }

        private static void copyString(ApplicationInfo dst, ApplicationInfo src, String field) {
            Object v = Reflect.get(src, field);
            if (v instanceof String) {
                Reflect.set(dst, field, v);
            }
        }

        private static void copyStrings(ApplicationInfo dst, ApplicationInfo src, String field) {
            Object v = Reflect.get(src, field);
            if (v instanceof String[]) {
                Reflect.set(dst, field, v);
            }
        }

        private static void copyObject(ApplicationInfo dst, ApplicationInfo src, String field) {
            Object v = Reflect.get(src, field);
            if (v != null) {
                Reflect.set(dst, field, v);
            }
        }
    }

    public static Loaded load(Context host, String targetPackage) throws Exception {
        return finish(prepare(host, targetPackage));
    }

    /**
     * 两段式装载的中间态：I/O 段产物，主线程段（目标代码执行）据此续跑。
     */
    public static final class Prepared {
        final Context host;
        final String targetPackage;
        final Context pluginCtx;
        final Object loadedApk;
        final ClassLoader cl;
        final Sandbox sandbox;
        final String hostPackage;
        final VirtualPackageParser.VirtualManifest virtualManifest;

        Prepared(Context host, String targetPackage, Context pluginCtx,
                 Object loadedApk, ClassLoader cl, Sandbox sandbox) {
            this(host, targetPackage, pluginCtx, loadedApk, cl, sandbox, null);
        }

        Prepared(Context host, String targetPackage, Context pluginCtx,
                 Object loadedApk, ClassLoader cl, Sandbox sandbox,
                 VirtualPackageParser.VirtualManifest virtualManifest) {
            this.host = host;
            this.targetPackage = targetPackage;
            this.pluginCtx = pluginCtx;
            this.loadedApk = loadedApk;
            this.cl = cl;
            this.sandbox = sandbox;
            this.virtualManifest = virtualManifest;
            this.hostPackage = host.getPackageName();
        }
    }

    /**
     * 装载 I/O 段（后台线程安全）：createPackageContext、provider 预注册、
     * ClassLoader 创建、cmdline/dataDir/NSC/身份修正——只包含引擎自身操作与
     * 系统 I/O，不执行目标代码。目标 app 的 makeApplication/Provider 初始化
     * 会校验主线程（如 androidx.startup 的 Looper 引用比较），因此目标代码段
     * （{@link #finish}）必须回到主线程。
     */
    public static Prepared prepare(Context host, String targetPackage) throws Exception {
        // WebView 在 API 28+ 要求数据目录后缀唯一，且必须在任何 WebView
        // 初始化前设置。单进程只服务一个目标，后缀按目标包名生成即可隔离
        // Cookie/缓存/ServiceWorker，避免目标之间的 WebView 数据互串。
        configureWebViewDataDirectory(targetPackage);
        // 目标代码执行前先记下真实 apk 路径：加固壳会把 ApplicationInfo.sourceDir
        // 改写成不可读伪路径，之后框架建 Activity Resources 会直接失败。
        capturePristine(host, targetPackage);
        // 重载外部存储环境变量：EXTERNAL_STORAGE 指向壳 obb 下的
        // scopedStorage/<目标包>，Java 层与原生层共用这一路径
        // （详见 StorageEnv.reloadStorageEnv）。
        StorageEnv.reloadStorageEnv(host);
        int flags = Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY;
        Context pluginCtx = host.createPackageContext(targetPackage, flags);
        Object loadedApk = Reflect.get(pluginCtx, "mPackageInfo");
        if (loadedApk == null) {
            throw new IllegalStateException("no LoadedApk in package context");
        }

        // makeApplication 之前预注册目标声明的 provider（鸡生蛋问题：部分
        // 插件框架在 Application.attachBaseContext 里就查自己的占坑 provider，
        // 而 registerLocalProviders 要等 installProviders——那时 authority 改写
        // 表还是空的，请求会被原样发到 AMS，撞上真实包的 exported 校验直接
        // Permission Denial。这里按 PackageInfo 声明先登记，cp 实例等装好后回填）。
        ProviderInstaller.preRegister(host, targetPackage);
        Sandbox sandbox = Sandbox.of(host);
        // 已安装目标优先用系统给的真实路径：sourceDir/nativeLibraryDir/
        // primaryCpuAbi 原样保留，只改 dataDir/uid。加固壳（360 jiagu / 易盾
        // np.protect / 乐固）会把这些字段与真实安装记录逐项比对，改指沙箱
        // 等于自报二次打包，常见表现是 native 层 SIGSEGV（SEGV_MAPERR 0x0）
        // 或引擎初始化直接 fail。只有系统路径不可用（未安装 / 预装解包目录
        // 缺失）时才回退到沙箱提取（NativeLibs.sandboxMode）。
        ApplicationInfo loadedInfo = (ApplicationInfo) Reflect.get(loadedApk, "mApplicationInfo");
        if (NativeLibs.useInstalledPaths(loadedInfo)) {
            NativeLibs.markInstalledPathsActive();
            Log.i(TAG, "native libs: keep installed paths nativeLibraryDir="
                    + loadedInfo.nativeLibraryDir + " primaryCpuAbi="
                    + Reflect.get(loadedInfo, "primaryCpuAbi")
                    + " sourceDir=" + loadedInfo.sourceDir);
        } else {
            // 原生库必须先于类加载器落地：类加载器的 linker namespace 在创建
            // 时固定搜索路径，目标 apk 以 "other apk" 身份装载时看不到系统
            // namespace（/system/lib64、/product_h/lib64），SoLoader 又会跳过
            // "系统已有" 的 DSO，导致 libc++_shared.so 这类依赖直接 FATAL。
            NativeLibs.install(loadedInfo, sandbox);
        }
        ClassLoader cl = pluginCtx.getClassLoader();
        if (NativeLibs.sandboxMode()) {
            // DexPathList 兜底：类加载器构造时通常已带上 nativeLibraryDir，
            // 个别 ROM 路径丢失时这里把沙箱 lib 目录反射补回 findLibrary 链。
            NativeLibs.addFilesLibToClassLoader(cl, sandbox);
        }

        // 把进程名（/proc/self/cmdline、PR_SET_NAME/comm）改成目标包名。
        // 加固包（如 360 jiagu）的原生层会比对 cmdline 与自身包名，宿主
        // 进程名会导致 StubApp 阶段 libjiagu JNI_OnLoad 返回 JNI_ERR。
        // 只改本地 argv 内存，AMS 侧 ProcessRecord（binder 身份）保持宿主不变。
        // 单进程克隆：cmdline 统一改成目标包名。
        setProcessName(targetPackage);

        injectDataDir(loadedApk, sandbox);
        clearNetworkSecurityConfig(loadedApk);

        // 先把插件 Context 的身份改成宿主：createPackageContext 产出的 ContextImpl
        // 自称 com.deepseek.chat，而 uid 是宿主的——Settings/AppOps 会判"冒充"直接抛
        // SecurityException。Application 的 base context 是另一个 ContextImpl（框架
        // makeApplication 时新建），所以下面还要再修一次。
        ContextIdentity.fixToHost(pluginCtx, host.getPackageName());
        return new Prepared(host, targetPackage, pluginCtx, loadedApk, cl, sandbox);
    }

    /**
     * 装载主线程段：makeApplication（含加固包解密、目标 Application
     * attach）、认领、外部目录映射、provider 安装、onCreate、launcher 解析。
     * 必须在主线程调用——androidx.startup 等 provider 与 Lifecycle 状态机
     * 显式校验 Looper.myLooper == Looper.getMainLooper。
     */
    public static Loaded finish(Prepared p) throws Exception {
        Loaded loaded = new Loaded(p.hostPackage, p.targetPackage, p.pluginCtx, p.cl,
                p.loadedApk, p.sandbox, p.virtualManifest);
        // 壳 so 预加载 + native 层 hook 二轮（诊断壳 native 的文件访问）。
        // 壳在 attachBaseContext 里 System.loadLibrary——预加载后它变幂等调用，
        // JNI_OnLoad 已在预加载阶段执行、GOT hook 先于壳的任何 native 调用。
        // 对齐原生启动时序：主线程 context classloader 先指目标 CL（原生在
        // handleBindApplication 早段设置，壳 JNI_OnLoad 的 FindClass 依赖它）。
        try {
            Thread.currentThread().setContextClassLoader(p.cl);
        } catch (Throwable ignored) {
        }
        // 不使用预加载：ART 的 JNI FindClass 依赖调用栈最近的 Java 帧
        // classloader，预加载时栈顶是宿主 CL，壳 JNI_OnLoad 的 FindClass
        // 会返回 null 并触发 JniAbort。插桩点放在
        // CloneInstrumentation.newApplication：先让壳类在目标 CL 上完成加载
        // 与 JNI_OnLoad，再 rehook、newInstance/attach。
        // makeApplication 前清 mInitialApplication——装载期间壳在 attach/onCreate 里调
        // Application.getCurrentApplication 拿到宿主实例是语义偏差；
        // 原生 bind 时序此阶段 mInitialApplication 本就是 null。
        try {
            Reflect.set(ActivityThreadCompat.current(), "mInitialApplication", null);
        } catch (Throwable ignored) {
        }
        applyBindCompat(loaded);
        // newApplication 阶段 CloneRuntime.loaded() 还是 null（要等 finish 返回），
        // 先把句柄交给 CloneInstrumentation，让 Application 的 base context
        // 能在 attachBaseContext 之前换成 CloneContext。
        CloneInstrumentation.setPending(loaded);
        try {
            try {
                com.minimundo.next.core.LogCapture.event("process-identity-before-make "
                        + CloneRuntime.processIdentitySnapshot(p.host));
            } catch (Throwable ignored) {
            }
            com.minimundo.next.core.LogCapture.event("application-make-begin");
            loaded.application = makeApplication(p.loadedApk, p.host);
            com.minimundo.next.core.LogCapture.event("application-make-done app="
                    + (loaded.application != null ? loaded.application.getClass().getName() : "null"));
        } finally {
            CloneInstrumentation.clearPending();
        }
        if (loaded.application == null) {
            // 目标 Application 初始化失败时不能留 null：ActivityThread
            // mInitialApplication 为空会让随后的 handleLaunchActivity 在
            // ConfigurationController 里 NPE，进程直接 FATAL。装一个普通
            // Application 兜住框架时序，目标自身功能仍可能在 Activity 里恢复。
            loaded.application = fallbackApplication(p);
        } else {
            Log.i(TAG, "application created: " + loaded.application.getClass().getName());
        }
        // 认领目标 Application（mInitialApplication + AppBindData），再触发生命周期。
        ApplicationBridge.adopt(loaded);
        if (loaded.application != null) {
            fixNullApplicationInfo(loaded);
        }
        // cleartext 策略对齐（NetCompat）：makeApplication 的
        // handleNewApplication 已按目标 info 重装策略单例（nscRes 清零 →
        // DefaultConfigSource → 允许 = targetSdk < 28），targetSdk >= 28 的
        // 目标对 http 一律拒绝。这里按目标声明意图放行，必须在
        // makeApplication 之后（单例会被重装覆盖）、目标首个网络调用
        // （Application.onCreate）之前生效。
        NetCompat.apply(loaded);
        if (loaded.application != null) {
            // 外部存储身份：目标的外部目录方法转到宿主上下文（见 CloneContext），
            // 否则 ContextImpl.getPackageName(=目标) 与 opPackageName(=宿主) 不一致，
            // StorageManagerService.mkdirs 会抛 "does not contain calling package"。
            if (wrapExternalDirs(loaded.application, p.host, loaded.loadedApk)) {
                Log.i(TAG, "application external dirs -> host context");
            }
            // Application 链身份修正：若不修，Application 的
            // ContextImpl.mBasePackageName 仍是目标包名。目标 app 用
            // Application context 弹 Toast / 发
            // Notification 时，ViewRootImpl 构造从 getBasePackageName 拿到
            // 目标包写进 LayoutParams.packageName，WMS 的
            // doesAddToastWindowRequireToken 按"包名+uid"校验直接拒。
            ContextIdentity.fixToHost(loaded.application, loaded.hostPackage);
        }
        // 把目标声明的 ContentProvider 装进本进程（对齐 Mundo p30.m2097e）：
        // 目标自查自身 authority 时先命中本地 mProviderMap，不再走 AMS 越权校验。
        mergeClassLoaderIntoHost(p.host, loaded);
        com.minimundo.next.core.LogCapture.event("providers-install-begin");
        ProviderInstaller.install(p.host, loaded);
        com.minimundo.next.core.LogCapture.event("providers-install-done");
        // 已安装目标从 PMS 取 receiver，免安装目标从同一份本地清单取；
        // 两条链路共享注册逻辑，不再让虚拟包静默丢失静态广播。
        ReceiverProxy.installReceivers(p.host, loaded.targetPackage, loaded.classLoader,
                loaded.targetPackage);
        if (loaded.application != null) {
            try {
                com.minimundo.next.core.LogCapture.event("application-onCreate-begin");
                loaded.application.onCreate();
                com.minimundo.next.core.LogCapture.event("application-onCreate-done");
                Log.i(TAG, "target Application onCreate: " + loaded.application.getClass().getName());
            } catch (Throwable t) {
                // Application 未完成时不能继续安装 Activity；目标 DI、组件注册和
                // 资源初始化可能只完成了一半，继续执行只会产生误导性的二次崩溃。
                Log.e(TAG, "target Application onCreate failed; abort target load", t);
                if (t instanceof Exception) {
                    throw (Exception) t;
                }
                throw new IllegalStateException("target Application onCreate failed", t);
            } finally {
                // 目标崩溃 SDK（CrashHandler/Bugly 之类）通常在 Application.onCreate
                // 里装自己的 UncaughtExceptionHandler，会把我们的兜底顶掉。目标
                // 初始化完成后立刻抢回最外层，否则之后的崩溃既不取证也不降级。
                if (com.minimundo.next.core.CompatFlags.crashGuard()) {
                    com.minimundo.next.core.CrashGuard.retake();
                }
            }
        }
        resolveLauncher(p.host, loaded);
        Log.i(TAG, "target loaded: " + p.targetPackage + " app=" + loaded.application
                + " launcher=" + loaded.launcherIntent);
        return loaded;
    }

    static void configureWebViewDataDirectory(String targetPackage) {
        if (Build.VERSION.SDK_INT < 28 || targetPackage == null) {
            return;
        }
        try {
            String suffix = "mm_" + targetPackage.replaceAll("[^A-Za-z0-9._-]", "_");
            android.webkit.WebView.setDataDirectorySuffix(suffix);
            Log.i(TAG, "webview data suffix -> " + suffix);
        } catch (Throwable t) {
            // 已设置过（同进程二次装载）或 WebView 尚未就绪时忽略；
            // 目标进程一次生命周期只装载一个目标，重复设置不影响隔离。
            Log.w(TAG, "webview data suffix failed", t);
        }
    }

    /** 把进程名改成目标包名（Process.setArgV0 为 hidden API，反射调用）。 */
    public static void setProcessName(String name) {
        try {
            Method m = android.os.Process.class.getMethod("setArgV0", String.class);
            m.invoke(null, name);
            Log.i(TAG, "process name -> " + name);
        } catch (Throwable t) {
            Log.w(TAG, "setArgV0 failed", t);
        }
    }

    /**
     * 把 /proc/self/comm（PR_SET_NAME）改成目标包名。setArgV0 只改
     * /proc/self/cmdline 的 argv[0]，不改 comm；主线程 comm 即进程 comm，
     * 须在主线程调用（prepareProcessIdentity 的 provider 阶段即在主线程）。
     * 部分加固壳/字节系进程判断读 comm 而非 cmdline。
     */
    public static void setCommName(String name) {
        try {
            Thread.currentThread().setName(name);
            Log.i(TAG, "process comm -> " + name);
        } catch (Throwable t) {
            Log.w(TAG, "set comm failed", t);
        }
    }

    /** 把 LoadedApk 的数据目录重定向到沙箱（Android 各代字段名不同，逐个尝试）。 */
    private static void injectDataDir(Object loadedApk, Sandbox sandbox) {
        File data = sandbox.dataDir();
        //noinspection ResultOfMethodCallIgnored
        data.mkdirs();
        Reflect.set(loadedApk, "mDataDir", data.getAbsolutePath());
        Reflect.set(loadedApk, "mDataDirFile", data);
        Reflect.set(loadedApk, "mCredentialProtectedDataDirFile", sandbox.dataDir());
        Reflect.set(loadedApk, "mDeviceProtectedDataDirFile", sandbox.dataDir());
        // 对齐 Mundo h60.m1010d：ApplicationInfo 的目录也指到沙箱（app 内
        // getApplicationInfo 快速路径）。
        alignApplicationInfo(Reflect.get(loadedApk, "mApplicationInfo"));
        Log.i(TAG, "sandbox dataDir -> " + data.getAbsolutePath());
    }

    /**
     * 记录目标包真实 apk 路径（必须在目标代码执行前调用），供
     * {@link #repairApkPaths} 在壳改写 sourceDir 后回写。
     */
    public static void capturePristine(Context host, String targetPackage) {
        try {
            ApplicationInfo ai = host.getPackageManager()
                    .getApplicationInfo(targetPackage, 0);
            if (ai == null) {
                return;
            }
            rememberPristine(ai);
        } catch (Throwable t) {
            Log.w(TAG, "capture pristine apk path failed", t);
        }
    }

    /** 只接受真实可读的 apk 路径作为快照，伪路径（不存在的深目录）一律丢弃。 */
    static void rememberPristine(ApplicationInfo ai) {
        if (ai == null || ai.packageName == null) {
            return;
        }
        String dir = ai.sourceDir != null ? ai.sourceDir
                : ai.publicSourceDir;
        if (dir == null || !isReadableFile(dir)) {
            return;
        }
        Paths old = PRISTINE.get(ai.packageName);
        if (old != null && isReadableFile(old.sourceDir)) {
            return;
        }
        PRISTINE.put(ai.packageName, new Paths(ai.sourceDir != null ? ai.sourceDir : dir,
                ai.publicSourceDir != null ? ai.publicSourceDir : dir));
        Log.i(TAG, "pristine apk path: " + dir);
    }

    private static boolean isReadableFile(String path) {
        try {
            File f = new File(path);
            return f.isAbsolute() && f.isFile() && f.canRead();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 把被目标（通常是加固壳）改写过的 sourceDir / publicSourceDir 回写成真实
     * apk 路径。只在当前值不可读时动手：真实路径正常时不覆盖，避免和壳的
     * 合法改写打架。
     */
    public static void repairApkPaths(ApplicationInfo ai) {
        if (ai == null || ai.packageName == null) {
            return;
        }
        Paths p = PRISTINE.get(ai.packageName);
        if (p == null) {
            // 快照缺失（非 prepare 入口）时用当前值兜底，能读到说明还没被改写。
            rememberPristine(ai);
            return;
        }
        ai.sourceDir = repairOne(ai, "sourceDir", ai.sourceDir, p.sourceDir);
        ai.publicSourceDir = repairOne(ai, "publicSourceDir", ai.publicSourceDir,
                p.publicSourceDir);
    }

    private static String repairOne(ApplicationInfo ai, String name, String cur, String good) {
        if (good == null || good.equals(cur) || isReadableFile(cur) || !isReadableFile(good)) {
            return cur;
        }
        Log.w(TAG, "apk path repaired: " + name + " len=" + (cur == null ? -1 : cur.length())
                + " tail=" + tail(cur) + " -> " + good);
        return good;
    }

    private static String tail(String s) {
        if (s == null) {
            return "null";
        }
        return s.length() <= 48 ? s : "..." + s.substring(s.length() - 45);
    }

    /**
     * 把 app 可见的 ApplicationInfo 目录对齐到沙箱（Mundo h60.m1010d / 虚拟 PMS
     * 等价物）。接受 ApplicationInfo 或 PackageInfo，按目标包名过滤。
     *
     * <p>加固包（360 jiagu）原生层按 ApplicationInfo.dataDir 定位解包目录；
     * 真实路径 /data/user/0/&lt;目标包&gt; 对宿主 uid 无访问权限，会导致
     * StubApp 阶段 libjiagu JNI_OnLoad 返回 JNI_ERR。</p>
     */
    public static void alignApplicationInfo(Object obj) {
        try {
            ApplicationInfo ai = null;
            if (obj instanceof ApplicationInfo) {
                ai = (ApplicationInfo) obj;
            } else if (obj instanceof PackageInfo) {
                ai = ((PackageInfo) obj).applicationInfo;
            }
            if (ai == null || !CloneConfig.enabled()
                    || !CloneConfig.target().equals(ai.packageName)) {
                return;
            }
            File data = Sandbox.of(Engine.context()).dataDir();
            rememberPristine(ai);
            ai.dataDir = data.getAbsolutePath();
            ai.deviceProtectedDataDir = data.getAbsolutePath();
            // nativeLibraryDir 只在沙箱模式下才改指沙箱：已安装目标保留系统给
            // 的真实目录（见 NativeLibs.useInstalledPaths 的说明）。
            if (NativeLibs.sandboxMode()) {
                File libDir = NativeLibs.existingLibDir(data);
                if (libDir != null) {
                    ai.nativeLibraryDir = libDir.getAbsolutePath();
                    // lib 目录末段就是 ABI，primaryCpuAbi 必须与之同源：加固壳按
                    // primaryCpuAbi 选 32/64 位载荷，和实际目录错位就取错 so。
                    // 该字段是隐藏 API，走反射写入，避免绑定具体 SDK 的字段表。
                    Reflect.set(ai, "primaryCpuAbi", libDir.getName());
                }
            }
            // 该方法是 getApplicationInfo / ActivityInfo 补丁的高频路径（每个组件
            // 查询都会走一遍），只在值变化时打日志，避免刷屏淹没现场。
            Object primaryAbi = Reflect.get(ai, "primaryCpuAbi");
            String libNow = primaryAbi + " " + ai.nativeLibraryDir;
            if (!libNow.equals(lastLibDirLogged)) {
                lastLibDirLogged = libNow;
                Log.i(TAG, "app info: primaryCpuAbi=" + primaryAbi
                        + " nativeLibraryDir=" + ai.nativeLibraryDir);
            }
            // credentialProtectedDataDir 在部分 SDK 级别无公共字段，反射兜底
            Reflect.set(ai, "credentialProtectedDataDir", data.getAbsolutePath());
            // 混合身份：目标 app 按"自己包名"从 PMS 查回
            // 的 uid 给宿主值——Process.myUid 是内核真相（zygote fork 定死），
            // 目标真实 uid（10308 类）与宿主（10311 类）不一致时自检/互检全炸
            // （UID_IDENTITY_MISMATCH + SELinux 类别与 appUid 派生不匹配）。
            // 反查方向（getPackagesForUid(宿主 uid)）由 VIdentity 并入目标包。
            ai.uid = Process.myUid();
            if (ai.processName == null || ai.processName.length() == 0) {
                ai.processName = ai.packageName;
            }
            // 清掉目标 NSC per-domain 规则：LoadedApk.makeApplicationInner 会经
            // NetworkSecurityConfigProvider.handleNewApplication 对比宿主/目标两份
            // ApplicationConfig，cleartext 状态不一致且任一带 per-domain 规则时直接抛
            // "Found multiple conflicting per-domain rules"。
            // AOSP 34 字段名为 networkSecurityConfigRes（ManifestConfigSource 按它
            // 走 XmlConfigSource/DefaultConfigSource 分叉）；置 0 后走默认 config，
            // 比对降级为取宽松者。字段名写错会静默失败。
            Object nscRes = Reflect.get(ai, "networkSecurityConfigRes");
            if (nscRes instanceof Integer) {
                NetCompat.noteOriginalNscRes((Integer) nscRes);
            }
            Reflect.set(ai, "networkSecurityConfigRes", 0);
            // 加固壳可能已经把 sourceDir 改成不可读的伪路径（np.protect 反 dump），
            // 每次对齐时顺手回写，保证框架随时拿到可用的 apk 路径。
            repairApkPaths(ai);
        } catch (Throwable t) {
            Log.w(TAG, "applicationInfo sandbox align failed", t);
        }
    }

    /** 目标自带的 networkSecurityConfig 会在宿主进程里解析，置空规避兼容问题。 */
    private static void clearNetworkSecurityConfig(Object loadedApk) {
        Reflect.set(loadedApk, "mNetworkSecurityConfig", null);
    }

    /**
     * 把 Context 的外部目录方法改走宿主上下文（见 {@link CloneContext}）。
     *
     * <p>直接反射改写 {@code ContextWrapper.mBase} 而非调 {@code attachBaseContext}：
     * 后者在部分 ROM 上是 protected 且带 "Base context already set" 守卫，二装会被拒。
     * 换 mBase 后其余调用全透传到原 ContextImpl，Resources/类加载不变。</p>
     */
    public static boolean wrapExternalDirs(ContextWrapper ctx, Context host, Object pluginLoadedApk) {
        try {
            Context base = ctx.getBaseContext();
            if (base instanceof CloneContext) {
                return true;
            }
            // outerContext = 被 wrap 的外层上下文（Application/Service
            // 实例），供 CloneContext.mOuterContext 占位字段消费。
            return Reflect.set(ctx, "mBase",
                    new CloneContext(base, host, pluginLoadedApk, ctx));
        } catch (Throwable t) {
            Log.w(TAG, "wrap external dirs failed", t);
            return false;
        }
    }

    /** 目标进程 bind 兼容项（移植自 VirtualApp VClientImpl.bindApplication）：
     * tmpdir、splitNames、AppComponentFactory。三项都属于"目标代码执行前必须
     * 就位"的状态：目标 Library 可能把临时文件写到 java.io.tmpdir；部分 SDK
     * 直接读 splitNames.length；使用 Hilt/Dagger 的 app 依赖自定义
     * AppComponentFactory 来实例化 Application/Activity/Service。
     *
     * <p>逐项独立 try/catch，ROM 缺字段只跳过当前项。</p>
     */
    private static void applyBindCompat(Loaded loaded) {
        ApplicationInfo ai = (ApplicationInfo) Reflect.get(loaded.loadedApk, "mApplicationInfo");
        if (ai == null) {
            ai = loaded.pluginContext.getApplicationInfo();
        }
        applyTmpDir(loaded);
        applySplitNames(ai);
        applyAppComponentFactory(loaded, ai);
    }

    /** 目标临时目录指向克隆 cache，避免与宿主/其它目标互相覆盖。 */
    private static void applyTmpDir(Loaded loaded) {
        try {
            File cache = loaded.sandbox.cacheDir();
            cache.mkdirs();
            System.setProperty("java.io.tmpdir", cache.getAbsolutePath());
            Log.i(TAG, "java.io.tmpdir -> " + cache.getAbsolutePath());
        } catch (Throwable t) {
            Log.w(TAG, "set tmpdir failed", t);
        }
    }

    /**
     * Android 8.0+ ApplicationInfo.splitNames 对无 split 的包为 null，
     * 部分 SDK 不做判空直接取 length。补空数组语义等价（无 split）。
     */
    private static void applySplitNames(ApplicationInfo ai) {
        if (Build.VERSION.SDK_INT < 26 || ai == null) {
            return;
        }
        try {
            if (ai.splitNames == null) {
                ai.splitNames = new String[0];
                Log.i(TAG, "ApplicationInfo.splitNames -> empty");
            }
        } catch (Throwable t) {
            Log.w(TAG, "splitNames fix failed", t);
        }
    }

    /**
     * 把目标的 AppComponentFactory 装到 LoadedApk。LoadedApk 构造期已按
     * ApplicationInfo 设置过时保持原值；为空才补，避免覆盖框架结果。
     */
    private static void applyAppComponentFactory(Loaded loaded, ApplicationInfo ai) {
        if (Build.VERSION.SDK_INT < 28 || ai == null
                || ai.appComponentFactory == null || ai.appComponentFactory.isEmpty()) {
            return;
        }
        try {
            Object existing = Reflect.get(loaded.loadedApk, "mAppComponentFactory");
            if (existing != null) {
                return;
            }
            Class<?> factoryClass = loaded.classLoader.loadClass(ai.appComponentFactory);
            Object factory = factoryClass.newInstance();
            if (Reflect.set(loaded.loadedApk, "mAppComponentFactory", factory)) {
                Log.i(TAG, "AppComponentFactory -> " + ai.appComponentFactory);
            }
        } catch (Throwable t) {
            Log.w(TAG, "set AppComponentFactory failed", t);
        }
    }

    /**
     * Android 15 上部分虚拟化/多开场景 makeApplication 后
     * Application.getApplicationInfo() 返回 null，WebView/Chromium 初始化
     * 直接 NPE。用装载期 ApplicationInfo 回填 LoadedApk。
     */
    private static void fixNullApplicationInfo(Loaded loaded) {
        try {
            Application app = loaded.application;
            if (app == null || app.getApplicationInfo() != null) {
                return;
            }
            ApplicationInfo ai = (ApplicationInfo) Reflect.get(loaded.loadedApk, "mApplicationInfo");
            if (ai == null) {
                ai = loaded.pluginContext.getApplicationInfo();
            }
            if (ai == null) {
                return;
            }
            Reflect.set(loaded.loadedApk, "mApplicationInfo", ai);
            Context base = app.getBaseContext();
            Object pkgInfo = base != null ? Reflect.get(base, "mPackageInfo") : null;
            if (pkgInfo != null) {
                Reflect.set(pkgInfo, "mApplicationInfo", ai);
            }
            Log.w(TAG, "Application.getApplicationInfo() was null, restored");
        } catch (Throwable t) {
            Log.w(TAG, "null ApplicationInfo fix failed", t);
        }
    }

    /**
     * 目标 Application 创建失败后的兜底实例。
     *
     * <p>目标 attachBaseContext 抛异常后 LoadedApk.mApplication 仍为空，
     * 后续 handleLaunchActivity 会在 ConfigurationController 里对 null
     * Application 取 Resources 再炸一次（框架 FATAL）。这里装一个普通
     * Application 把框架时序补齐；目标自身初始化缺口由业务层承担。</p>
     */
    private static Application fallbackApplication(Prepared p) {
        try {
            Context base = new CloneContext(p.pluginCtx, p.host, p.loadedApk, null,
                    p.pluginCtx.getResources());
            Application app = android.app.Instrumentation.newApplication(
                    Application.class, base);
            Reflect.set(p.loadedApk, "mApplication", app);
            Log.w(TAG, "target application unavailable, plain Application installed");
            return app;
        } catch (Throwable t) {
            Log.w(TAG, "plain Application fallback failed", t);
            return null;
        }
    }

    private static Application makeApplication(Object loadedApk, Context host) {
        Application existing = (Application) Reflect.get(loadedApk, "mApplication");
        if (existing != null) {
            return existing;
        }
        // 装载期把 mInstrumentation 临时换回系统实例：目标 attachBaseContext 的
        // 整个调用栈必须与参考实现一致（LoadedApk.makeApplication ->
        // Instrumentation.newApplication -> AppComponentFactory ->
        // Application.attach），否则加固壳做栈扫描就能看到
        // com.minimundo.next.clone.CloneInstrumentation 这一帧（aurora/EPIC
        // 现场即在这条链上寄存器清零跳 0）。
        Object thread = null;
        Object current = null;
        Instrumentation systemInst = null;
        try {
            thread = ActivityThreadCompat.current();
            current = Reflect.get(thread, "mInstrumentation");
            if (current instanceof CloneInstrumentation) {
                systemInst = ((CloneInstrumentation) current).delegate();
            } else if (current instanceof Instrumentation) {
                systemInst = (Instrumentation) current;
            }
            if (systemInst != null && systemInst != current) {
                if (Reflect.set(thread, "mInstrumentation", systemInst)) {
                    Log.i(TAG, "makeApplication with system instrumentation (stack purity)");
                } else {
                    Log.w(TAG, "mInstrumentation swap rejected (hidden api?), "
                            + "target will see clone instrumentation frame");
                }
            } else if (systemInst == null) {
                Log.w(TAG, "no system instrumentation available: current="
                        + (current == null ? "null" : current.getClass().getName()));
            }
            Method make = Reflect.findMethod(loadedApk.getClass(),
                    "makeApplication", boolean.class, android.app.Instrumentation.class);
            if (make == null) {
                Log.w(TAG, "LoadedApk.makeApplication not found");
                return null;
            }
            Application app = (Application) make.invoke(loadedApk, false, systemInst);

            if (app != null) {
                // 身份必须在任何业务代码之前修正：目标 App 初始化常读 Settings/AppOps。
                ContextIdentity.fixToHost(app, host.getPackageName());
                // attachBaseContext 期间目标代码已经取过的服务，实例连同它捕获的
                // 未修复 context 一起被 ContextImpl.mServiceCache 记下，之后
                // getSystemService 直接命中旧实例、绕过 ServiceCacheHook 的包名
                // 改写。清槽位强制重建——重建会走已安装的钩子，代理重新挂上
                // （含 NotificationManager 的换绑 binder），整表清空是安全的。
                clearServiceCache(app.getBaseContext());
                clearServiceCache(host);
            }
            return app;
        } catch (Throwable t) {
            Log.w(TAG, "makeApplication failed", t);
            return null;
        } finally {
            // 目标 Application 建完立刻换回 CloneInstrumentation：Activity
            // 侧的生命周期转发与身份修正仍依赖它。
            if (systemInst != null && systemInst != current) {
                Reflect.set(thread, "mInstrumentation", current);
            }
        }
    }

    /**
     * 把目标 classloader 并入本进程默认解析链。
     *
     * <p>壳组件（坑位 Service/Receiver/Activity）的跨进程 Intent/Bundle 由
     * ActivityThread 按 <b>宿主</b> LoadedApk 的 classloader 反序列化——目标包
     * 的自定义 Parcelable 解析时 ClassNotFound，上报线程触发
     * BadParcelableException。这里用双委托 loader
     * 替换宿主 LoadedApk 的
     * mClassLoader：目标类命中目标 dex，其余走宿主原链。宿主类名带
     * minimundo 前缀与目标无冲突，java./android. 由 bootstrap 兜底。</p>
     */
    private static void mergeClassLoaderIntoHost(Context host, Loaded loaded) {
        try {
            if (loaded.classLoader == null) {
                return;
            }
            Object hostLoadedApk = Reflect.get(host, "mPackageInfo");
            if (hostLoadedApk == null) {
                Log.w(TAG, "merge loader: no host LoadedApk");
                return;
            }
            final ClassLoader targetCl = loaded.classLoader;
            ClassLoader hostCl = (ClassLoader) Reflect.get(hostLoadedApk, "mClassLoader");
            if (hostCl == null) {
                hostCl = ApkLoader.class.getClassLoader();
            }
            final ClassLoader parent = hostCl;
            // 继承 PathClassLoader 而非裸 ClassLoader（Pulse `cf0` 同构）：裸
            // ClassLoader 没有 DexPathList，ART 的 Runtime.nativeLoad 会打
            // "Unsupported class loader" 且找不到原生库——宿主链上任何
            // System.loadLibrary 都会失败。dexPath 用宿主自己的 apk，让合并链
            // 具备正常的 findLibrary/namespace 语义；类定义仍由下面的
            // loadClass 决定（target-first），不会重复定义宿主已有类。
            String hostDexPath = host.getApplicationInfo() != null
                    ? host.getApplicationInfo().sourceDir : null;
            ClassLoader merged = new PathClassLoader(
                    hostDexPath != null ? hostDexPath : "", parent) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve)
                        throws ClassNotFoundException {
                    Class<?> c = findLoadedClass(name);
                    if (c == null) {
                        if (!name.startsWith("java.") && !name.startsWith("android.")) {
                            // 宿主自身类 parent-first，避免 com.minimundo.next.*
                            // 每次都先在目标 PathClassLoader 中 miss 一轮。
                            // 其余类维持 target-first，保留目标 app 类的同名
                            // 覆盖语义。
                            boolean hostOwned = name.startsWith("com.minimundo.next.");
                            if (!hostOwned) {
                                try {
                                    c = targetCl.loadClass(name);
                                } catch (ClassNotFoundException ignored) {
                                }
                            }
                            if (c == null) {
                                c = parent.loadClass(name);
                            }
                        }
                        if (c == null) {
                            c = parent.loadClass(name);
                        }
                    }
                    if (resolve) {
                        resolveClass(c);
                    }
                    return c;
                }
            };
            // 合并链也要能解析沙箱原生库：宿主侧的 loadLibrary 走它。
            // 真实路径模式下（已安装目标）沙箱目录不存在，跳过即可。
            if (NativeLibs.sandboxMode()) {
                NativeLibs.addFilesLibToClassLoader(merged, loaded.sandbox);
            }
            Reflect.set(hostLoadedApk, "mClassLoader", merged);
            Log.i(TAG, "target classloader merged into host default chain");
        } catch (Throwable t) {
            Log.w(TAG, "merge classloader failed", t);
        }
    }

    /**
     * 清掉 ContextImpl 上被污染的服务实例缓存。
     *
     * <p>API 26+ 的服务实例缓存挂 {@code ContextImpl.mServiceCache}
     * （{@code Object[]}，槽位由 {@code SystemServiceRegistry} 的 fetcher 索引；
     * 个别 ROM 是 Map）。静态 {@code SystemServiceRegistry} 里只有 fetcher 表，
     * 没有实例缓存——之前按 {@code sServiceCache}/{@code sServices} 找静态字段
     * 在任何现代 ROM 上都不存在，只会每次打一条 warn。</p>
     *
     * <p>清空而非按名删：槽位是数组下标，按服务名删不现实；重建走
     * {@link com.minimundo.next.core.ServiceCacheHook}，代理会重新包上。</p>
     */
    private static void clearServiceCache(Context ctx) {
        Object impl = ctx != null ? ContextIdentity.unwrap(ctx) : null;
        if (impl == null) {
            return;
        }
        try {
            Object cache = Reflect.get(impl, "mServiceCache");
            int cleared = 0;
            if (cache instanceof Object[]) {
                Object[] slots = (Object[]) cache;
                for (int i = 0; i < slots.length; i++) {
                    if (slots[i] != null) {
                        slots[i] = null;
                        cleared++;
                    }
                }
            } else if (cache instanceof java.util.Map) {
                cleared = ((java.util.Map<?, ?>) cache).size();
                ((java.util.Map<?, ?>) cache).clear();
            }
            if (cleared > 0) {
                Log.i(TAG, "service cache cleared: " + cleared + " entries");
            }
        } catch (Throwable t) {
            Log.v(TAG, "service cache clear failed", t);
        }
    }

    /** 解析目标 app 的启动 Activity（MAIN/LAUNCHER）。 */
    private static void resolveLauncher(Context host, Loaded loaded) {
        if (loaded.virtualManifest != null) {
            String cls = loaded.virtualManifest.launcherClass;
            if (cls != null) {
                loaded.launcherIntent = new Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClassName(loaded.targetPackage, cls);
                loaded.launcherInfo = loaded.virtualManifest.activityMap.get(cls);
                return;
            }
            Log.w(TAG, "no launcher in virtual manifest: " + loaded.targetPackage);
            return;
        }
        PackageManager pm = host.getPackageManager();
        Intent launch = pm.getLaunchIntentForPackage(loaded.targetPackage);
        if (launch == null) {
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            main.setPackage(loaded.targetPackage);
            List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
            if (!ris.isEmpty()) {
                ResolveInfo ri = ris.get(0);
                launch = new Intent(Intent.ACTION_MAIN);
                launch.addCategory(Intent.CATEGORY_LAUNCHER);
                launch.setClassName(ri.activityInfo.packageName, ri.activityInfo.name);
            }
        }
        if (launch == null || launch.getComponent() == null) {
            Log.w(TAG, "no launcher activity for " + loaded.targetPackage);
            return;
        }
        loaded.launcherIntent = launch;
        try {
            loaded.launcherInfo = pm.getActivityInfo(launch.getComponent(),
                    PackageManager.GET_META_DATA);
        } catch (Throwable t) {
            Log.w(TAG, "launcher ActivityInfo unavailable", t);
        }
    }
}
