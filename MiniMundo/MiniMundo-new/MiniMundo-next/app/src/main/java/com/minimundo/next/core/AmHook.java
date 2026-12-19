package com.minimundo.next.core;

import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import com.minimundo.next.clone.ApkLoader;
import com.minimundo.next.clone.CloneConfig;
import com.minimundo.next.clone.IntentRedirector;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * AMS/PMS Singleton 直换（Mundo lv0 复刻）。
 *
 * <p>Mundo 做法：拿 {@code ActivityManager.IActivityManagerSingleton}
 * 与 {@code ActivityThread.sPackageManager} 两个进程级 Singleton，
 * 用动态代理直换 {@code mInstance}——框架全部 AMS/PMS 调用先经代理。
 * 这两个 Singleton 与 ServiceManager.sCache 互补：前者是框架缓存值
 * （换值），后者是取服务路径（换根）。</p>
 *
 * <p>虚拟化逻辑：
 * <ol>
 *   <li>startActivity：component 指向目标包的 Intent 重定向到占坑壳（单插件克隆）</li>
 *   <li>getPackagesForUid：宿主 uid 的包列表并入目标包</li>
 * </ol></p>
 */
public final class AmHook {

    private static final String TAG = "MiniMundo";

    /**
     * {@code ActivityManager.START_DELIVERED_TO_TOP} 的值（隐藏常量，避免
     * 编译期绑定公开 SDK 不存在的字段）。设备侧常量值长期稳定为 2。
     */
    private static final int START_DELIVERED_TO_TOP = 2;

    private AmHook() {
    }

    public static void install() {
        try {
            hookAmSingleton();
        } catch (Throwable t) {
            Log.e(TAG, "ams hook failed", t);
        }
        // A10+ 的 startActivity 走 IActivityTaskManager（"activity_task"），
        // 不走 IActivityManager。宿主上下文发出的 ghost intent 会被 ATM 按
        // manifest 解析拒绝，因此重定向必须装在 ATM 上。
        try {
            hookAtmSingleton();
        } catch (Throwable t) {
            Log.e(TAG, "atm hook failed", t);
        }
        try {
            hookPmsSingleton();
        } catch (Throwable t) {
            Log.e(TAG, "pms hook failed", t);
        }
    }

    private static void hookAtmSingleton() throws Exception {
        Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
        Field singletonF = atmClass.getDeclaredField("IActivityTaskManagerSingleton");
        singletonF.setAccessible(true);
        Object singleton = singletonF.get(null);
        if (singleton == null) {
            Log.e(TAG, "IActivityTaskManagerSingleton null");
            return;
        }
        Object orig = singleton.getClass().getMethod("get").invoke(singleton);
        Class<?> iface = Class.forName("android.app.IActivityTaskManager");
        Object proxy;
        if (orig instanceof IBinder) {
            Object asIface = Class.forName("android.app.IActivityTaskManager$Stub")
                    .getMethod("asInterface", IBinder.class)
                    .invoke(null, orig);
            proxy = Proxy.newProxyInstance(iface.getClassLoader(),
                    new Class<?>[]{iface}, new Handler("activity_task", asIface));
        } else if (iface.isInstance(orig)) {
            proxy = Proxy.newProxyInstance(iface.getClassLoader(),
                    new Class<?>[]{iface}, new Handler("activity_task", orig));
        } else {
            Log.e(TAG, "unexpected atm singleton type: " + orig);
            return;
        }
        Field instanceF = findFieldUp(singleton.getClass(), "mInstance");
        if (instanceF == null) {
            Log.e(TAG, "atm Singleton.mInstance not found in hierarchy");
            return;
        }
        instanceF.setAccessible(true);
        instanceF.set(singleton, proxy);
        Log.i(TAG, "IActivityTaskManagerSingleton.mInstance replaced");
    }

    private static void hookAmSingleton() throws Exception {
        Class<?> amClass = Class.forName("android.app.ActivityManager");
        Field singletonF = amClass.getDeclaredField("IActivityManagerSingleton");
        singletonF.setAccessible(true);
        Object singleton = singletonF.get(null);
        if (singleton == null) {
            Log.e(TAG, "IActivityManagerSingleton null");
            return;
        }
        Object orig = singleton.getClass().getMethod("get").invoke(singleton);
        Class<?> iface = Class.forName("android.app.IActivityManager");
        Object proxy;
        if (orig instanceof IBinder) {
            Object asIface = Class.forName("android.app.IActivityManager$Stub")
                    .getMethod("asInterface", IBinder.class)
                    .invoke(null, orig);
            proxy = Proxy.newProxyInstance(iface.getClassLoader(),
                    new Class<?>[]{iface}, new Handler("activity", asIface));
        } else if (iface.isInstance(orig)) {
            proxy = Proxy.newProxyInstance(iface.getClassLoader(),
                    new Class<?>[]{iface}, new Handler("activity", orig));
        } else {
            Log.e(TAG, "unexpected singleton type: " + orig);
            return;
        }
        // mInstance 声明在 android.util.Singleton 基类，而 Singleton 字段
        // 常位于匿名子类中，getDeclaredField 只查本类字段，因此沿继承链
        // 向上查找。
        Field instanceF = findFieldUp(singleton.getClass(), "mInstance");
        if (instanceF == null) {
            Log.e(TAG, "Singleton.mInstance not found in hierarchy");
            return;
        }
        instanceF.setAccessible(true);
        instanceF.set(singleton, proxy);
        Log.i(TAG, "IActivityManagerSingleton.mInstance replaced");
    }

    /** 沿继承链查找字段（AOSP Singleton.mInstance 在基类）。 */
    private static Field findFieldUp(Class<?> start, String name) {
        for (Class<?> c = start; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static void hookPmsSingleton() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object atInstance = com.minimundo.next.clone.ActivityThreadCompat.current();
        Field pmF = at.getDeclaredField("sPackageManager");
        pmF.setAccessible(true);
        Object orig = atInstance != null ? pmF.get(atInstance) : pmF.get(null);
        if (orig == null) {
            // 触发初始化：任一 PackageManager 调用会填充 sPackageManager
            orig = pmF.get(null);
        }
        if (orig == null) {
            Log.e(TAG, "sPackageManager null, pms hook skipped");
            return;
        }
        Class<?> iface = Class.forName("android.content.pm.IPackageManager");
        Object proxy = Proxy.newProxyInstance(iface.getClassLoader(),
                new Class<?>[]{iface}, new Handler("package", orig));
        if (atInstance != null) {
            pmF.set(atInstance, proxy);
        } else {
            pmF.set(null, proxy);
        }
        Log.i(TAG, "ActivityThread.sPackageManager replaced");
    }

    /**
     * 收尾类方法判定：这些调用会让 ActivityRecord 离开任务，进而下发
     * DestroyActivityItem。只按前缀匹配，避免依赖具体重载签名。
     */
    static boolean isTaskFinishMethod(String name) {
        return name.startsWith("finishActivity")
                || "finishTask".equals(name)
                || "removeTask".equals(name)
                || "detachTask".equals(name);
    }

    static final class Handler extends ServiceCacheHook.BlockadeHandler {

        /** 本代理是否挂在 Activity 启动路径上（构造时算好，invoke 高频路径不重复比较）。 */
        final boolean mIsActivityTask;

        Handler(String service, Object origin) {
            super(service, origin);
            mIsActivityTask = "activity".equals(service) || "activity_task".equals(service);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            // 检测点取证：目标识别克隆时用的自检 API 在这里留痕（限频）。
            DetectProbe.observe(mService, name, args);
            if (mIsActivityTask) {
                // A14+：Activity.finish() 与生命周期上报走 ActivityClient ->
                // IActivityClientController，控制器恰是本方法返回值并被
                // ActivityClient.INTERFACE_SINGLETON 长期缓存。不包装返回值，
                // 目标自发的 finish 绕开本代理，finish trace 抓不到。
                if ("getActivityClientController".equals(name)) {
                    return wrapClientController(super.invoke(proxy, method, args));
                }
                // Activity 生命周期被系统提前收尾时，唯一上游就是本进程的
                // finish/removeTask 调用。打调用栈才能区分"目标自己 finish"
                // 与"框架清理"，黑屏排查靠这一行定位到具体业务代码。
                if (isTaskFinishMethod(name) && CloneConfig.enabled()) {
                    AmIntentPolicy.logFinishTrace(name);
                }
                if (name.startsWith("startActivity") && CloneConfig.enabled()) {
                    // callingPackage（args[1]）透传目标包名会触发 uid 归属校验：
                    // "package X does not belong to uid Y"。无论 Intent 是否重定向，
                    // 包名都必须改写成宿主（对齐 Solo IntentRedirector）。
                    AmIntentPolicy.rewriteCallerPackage(args);
                    // 授权引导 intent 的 data 可能为空包名或目标包名，设置页
                    // 解析不到宿主，授权后 AppOps 仍不过检；先补成宿主包名。
                    AmIntentPolicy.fixManageStorageIntent(args);
                    Intent redirected = AmIntentPolicy.redirectGhostIntent(args);
                    if (redirected != null) {
                        Object res = method.invoke(mOrigin, args);
                        if (res instanceof Integer && (Integer) res != 0) {
                            int code = (Integer) res;
                            if (code == START_DELIVERED_TO_TOP) {
                                // 壳已在栈顶，系统只投递 onNewIntent——不是失败，
                                // 真实 Intent 由事务桥 NewIntentItem 分支还原。
                                Log.v(TAG, "ams stub delivered to top: "
                                        + redirected.getComponent().getClassName());
                            } else {
                                Log.w(TAG, "ams start rejected: code=" + code
                                        + " stub=" + redirected.getComponent().getClassName()
                                        + " real=" + IntentRedirector.describe(redirected));
                            }
                        }
                        return res;
                    }
                }
                // registerReceiver*：系统校验 callerPackage 必须属于调用方
                // uid，目标包名挂在宿主 uid 下会抛 "Given caller package X
                // is not running in process Y"。改成宿主包名即可通过校验；
                // 广播仍经已注册的 IIntentReceiver 派发。
                if (AmIntentPolicy.isReceiverMethod(name)) {
                    AmIntentPolicy.rewriteCallerPackage(args);
                }
                // PendingIntent 申请：getIntentSender* 的 packageName 参数
                // （args[1]）同样过 uid 归属校验，目标包名会触发
                // "not allowed to send as package ..."。改宿主后
                // PendingIntent 落在宿主名下，本进程 send 不再受限。
                if (AmIntentPolicy.isIntentSenderMethod(name)) {
                    AmIntentPolicy.rewriteCallerPackage(args);
                    // PendingIntent 参数里可能带 AttributionSource（A34
                    // getIntentSenderWithFeature），身份一并改成宿主。
                    PackageArgs.rewrite(args);
                    // 目标组件必须在这里就换成占坑壳：PendingIntent 由系统
                    // 在任意时刻、甚至宿主进程已死亡时发送，届时不会再经过
                    // 目标进程的 hook。外壳 Intent 仍带真实目标 Intent，
                    // 落地后由事务桥还原。
                    AmIntentPolicy.redirectPendingIntent(args);
                }
                // 目标自查运行进程：AMS 侧的 processName 是宿主真实进程名
                // （com.minimundo.next:target），目标按包名比对会判定自己
                // 不在运行或不是主进程。mBoundApplication 的改写覆盖不到
                // 本接口，必须在这里把本进程条目还原成目标包名。
                if ("getRunningAppProcesses".equals(name) && CloneConfig.enabled()) {
                    return AmIntentPolicy.rewriteRunningProcessName(
                            super.invoke(proxy, method, args), CloneConfig.target());
                }
                // 目标自查运行中服务：占坑壳组件名还原为目标组件名，否则
                // getRunningServices 只看到宿主包下的壳类，业务判断错位。
                if ("getRunningServices".equals(name)) {
                    return AmIntentPolicy.rewriteRunningServices(
                            super.invoke(proxy, method, args));
                }
                // 任务查询：callingPackage 换成宿主（否则 AMS 以 uid 不归属拒绝），
                // 返回列表再把包名换回目标。
                if ("getAppTasks".equals(name) || "getTasks".equals(name)) {
                    AmIntentPolicy.rewriteTaskCaller(args);
                    return AmIntentPolicy.rewriteTaskPackages(
                            super.invoke(proxy, method, args));
                }
                if ("getRunningServiceControlPanel".equals(name)) {
                    AmIntentPolicy.redirectControlPanelComponent(args);
                    return AmIntentPolicy.rewriteRunningServices(
                            super.invoke(proxy, method, args));
                }
                // 前台服务 / 停止自身：目标 Service 构造出的 ComponentName 是
                // 「目标包 + 壳类名」，与 AMS 侧 record（宿主包 + 壳类名）不等，
                // findServiceLocked 返回 null 后调用被静默丢弃——前台服务必然
                // 超时 RemoteServiceException，stopSelf 也停不掉。包名换回宿主。
                if ("setServiceForeground".equals(name) || "stopServiceToken".equals(name)) {
                    AmIntentPolicy.rewriteStubComponentName(args);
                }
                // startForeground 的通知要先修好再过 AMS：渠道不存在或小图标缺失
                // 时 AMS 直接 killMisbehavingService 杀进程（客户端表现为
                // "Bad notification for startForeground"），而克隆里目标建的渠道
                // 常常落在宿主包下、甚至压根没建。
                if ("setServiceForeground".equals(name) && args != null) {
                    for (int i = 0; i < args.length; i++) {
                        if (args[i] instanceof android.app.Notification) {
                            args[i] = ForegroundNotificationFixer.fix(
                                    Engine.context(), (android.app.Notification) args[i]);
                        }
                    }
                }
                // 服务占坑：目标 Service 的 Intent 换成宿主占坑壳过 AMS 安检，
                // 真实目标 Intent 负在 extra，由 CloneStubService 转发（对齐 Mundo）。
                if (AmIntentPolicy.isServiceMethod(name)) {
                    Intent redirected = AmIntentPolicy.redirectServiceIntent(args);
                    if (redirected != null) {
                        return method.invoke(mOrigin, args);
                    }
                }
                // provider：先把目标 authority 改到占坑壳（避免越权），再把返回的
                // Holder 上的 IContentProvider 包一层——后续每次调用都改写
                // AttributionSource 为宿主身份（对齐 Solo ContentProviderHolderBridge）。
                // callingPackage 必须一并改写：AMS 校验包名 uid 归属，
                // 目标包名挂在宿主 uid 上会抛 "does not match caller's uid"。
                if ("getContentProvider".equals(name) || "getContentProviderExternal".equals(name)) {
                    // 重入保护：authority 改写成占坑壳后，客户端 installProvider 会
                    // 再走一次 createPackageContext -> getApplicationInfo -> Mira PM
                    // -> BinderProvider -> acquireProvider -> 本代理，形成自环。
                    // 实测 6491 层后 StackOverflowError，被 CheckColdStartValidTask
                    // 吞掉后判成"版本不安全"直接不加载界面。递归重入时原样透传，
                    // 让 AMS 自己按真实 authority 报错，Mira 再走它的回落路径。
                    // 使用进程级 AtomicInteger 而非 ThreadLocal：AIDL binder 回调可能
                    // 在不同线程上触发，ThreadLocal 跨线程计数归零会漏掉重入检测。
                    if (PROVIDER_DEPTH.get() > 0) {
                        // 只修 caller：不修的话 AMS 会以"包名与 uid 不匹配"拒绝，
                        // Mira 的 BinderProvider 依旧拿不到结果。authority 不动，
                        // 避免再次触发本代理的占坑改写。
                        AmIntentPolicy.rewriteCallerPackage(args);
                        if (REENTRY_LOGGED.compareAndSet(false, true)) {
                            Log.w(TAG, "provider re-entry, passing through: "
                                    + (args != null && args.length > 0 ? args[0] : null));
                        }
                        return super.invoke(proxy, method, args);
                    }
                    PROVIDER_DEPTH.incrementAndGet();
                    try {
                    AmIntentPolicy.rewriteCallerPackage(args);
                    String realAuth = AmIntentPolicy.rewriteProviderAuthority(args);
                    Object holder;
                    try {
                        holder = super.invoke(proxy, method, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        // 真实 provider 被系统拒绝（自定义权限/未导出）时回落占坑壳。
                        Throwable cause = e.getCause() != null ? e.getCause() : e;
                        realAuth = AmIntentPolicy.fallbackToStub(args, cause);
                        if (realAuth == null) {
                            throw cause;
                        }
                        holder = super.invoke(proxy, method, args);
                    }
                    // Blockade 会把 SecurityException 兜成 null Holder：同样回落一次。
                    if (holder == null && realAuth == null) {
                        realAuth = AmIntentPolicy.fallbackToStub(args, null);
                        if (realAuth != null) {
                            holder = super.invoke(proxy, method, args);
                        }
                    }
                    if (realAuth != null) {
                        AmIntentPolicy.restoreHolderAuthority(holder, realAuth);
                    }
                    return ContentProviderBridge.wrapHolder(holder);
                    } finally {
                        PROVIDER_DEPTH.decrementAndGet();
                    }
                }
                if ("getPackagesForUid".equals(name) && args != null && args.length > 0
                        && args[0] instanceof Integer) {
                    // 高频路径（系统各处 checkPackage 都会调），保持零日志。
                    String[] v = VIdentity.packagesForUid((Integer) args[0]);
                    if (v != null) {
                        DetectProbe.identity(name, args, v);
                        return v;
                    }
                }
                // 权限自查：分身 app 与目标同 uid 不同包，服务端按目标包查不到
                // 授权记录（详见 AmIntentPolicy.GRANTED_PERMISSIONS）。高频路径，
                // 零日志。仅在克隆运行时生效，宿主自身行为不受影响。
                if ("checkPermission".equals(name) && CloneConfig.enabled()
                        && AmIntentPolicy.checkPermissionGranted(args)) {
                    return android.content.pm.PackageManager.PERMISSION_GRANTED;
                }
            } else if ("package".equals(mService)) {
                // 未安装目标必须由本地清单完整应答。先识别再调用，避免对无关
                // PMS 查询反复解析 APK；其他包继续下面的真实安装兼容逻辑。
                try {
                    com.minimundo.next.clone.VirtualPackageQueries.Result virtual =
                            com.minimundo.next.clone.VirtualPackageQueries.query(method, args);
                    if (virtual.handled) {
                        return virtual.value;
                    }
                } catch (Throwable t) {
                    // ROM 的 ParceledListSlice 等返回类型不同时回退原 PMS，
                    // 而不是把代理构造异常冒充成目标包错误。
                    Log.w(TAG, "virtual PMS query fallback: " + name, t);
                }
                if ("getPackagesForUid".equals(name) && args != null && args.length > 0
                        && args[0] instanceof Integer) {
                    String[] v = VIdentity.packagesForUid((Integer) args[0]);
                    if (v != null) {
                        return v;
                    }
                }
                // uid 归属自洽：getPackageUid(目标) 必须等于 Process.myUid()，
                // getNameForUid(本 uid) 必须报目标包名。否则目标用
                // "getPackageUid(getPackageName()) == Process.myUid()" 一行就能
                // 判定自己不是原生进程（服务端返回的是目标真实安装 uid）。
                if (("getPackageUid".equals(name) || "getPackageUidAsUser".equals(name))
                        && args != null && args.length > 0 && args[0] instanceof String
                        && CloneConfig.enabled() && CloneConfig.target().equals(args[0])) {
                    DetectProbe.identity(name, args, android.os.Process.myUid());
                    return android.os.Process.myUid();
                }
                if (("getNameForUid".equals(name) || "getNamesForUid".equals(name))
                        && args != null && args.length > 0 && args[0] instanceof Integer
                        && (Integer) args[0] == android.os.Process.myUid()
                        && CloneConfig.enabled()) {
                    Object v = "getNameForUid".equals(name)
                            ? CloneConfig.target()
                            : new String[]{CloneConfig.target()};
                    DetectProbe.identity(name, args, v);
                    return v;
                }
                // 已安装列表里剔掉宿主自身：uid 归属、包列表都已指向目标，
                // 列表里还挂着 com.minimundo.next 等于自报家门。
                if ((name.startsWith("getInstalledPackages")
                        || name.startsWith("getInstalledApplications"))
                        && CloneConfig.enabled()) {
                    return filterInstalled(super.invoke(proxy, method, args));
                }
                // Mundo h60.m1012f 虚拟 PMS 等价物：app 自查包信息时把返回的
                // ApplicationInfo 目录对齐到沙箱。加固包（360 jiagu）原生层经
                // PMS 拿 dataDir 定位私有目录，真实路径 /data/user/0/<目标包>
                // 对宿主 uid 无访问权限，会导致 libjiagu JNI_OnLoad 返回 JNI_ERR。
                if (("getPackageInfo".equals(name) || "getApplicationInfo".equals(name)
                        || "getPackageInfoAsUser".equals(name)
                        || "getApplicationInfoAsUser".equals(name))
                        && args != null && args.length > 0 && args[0] instanceof String
                        && CloneConfig.enabled()
                        && CloneConfig.target().equals(args[0])) {
                    Object result = super.invoke(proxy, method, args);
                    DetectProbe.packageResult(name, args, result);
                    ApkLoader.alignApplicationInfo(result);
                    return result;
                }
            }
            Object out = super.invoke(proxy, method, args);
            String m = method.getName();
            if (DetectProbe.isSignatureQuery(m, args)) {
                DetectProbe.packageResult(m, args, out);
            } else if ("getInstallerPackageName".equals(m)
                    || "getInstallSourceInfo".equals(m)
                    || "getInstallSourceInfoAsUser".equals(m)) {
                DetectProbe.identity(m, args, out);
            }
            return out;
        }
    }

    /**
     * 已安装列表修正：剔掉宿主包条目，并把目标包条目的 uid/目录对齐到当前进程。
     *
     * <p>只剔宿主不够。列表里目标包带着它的<b>真实安装 uid</b>（如 18712），而
     * {@code getPackageUid(目标)} 已按"克隆进程即目标进程"报宿主 uid（18838）。
     * 目标只要把两个数一比就知道自己不在原生进程里——这正是"版本不安全"这类
     * 冷启动校验最省事的判据。这里把条目本身也对齐，两个来源口径一致。</p>
     *
     * <p>优先原地改内部列表并返回同一个 slice：避免反射构造
     * {@code ParceledListSlice}（部分 ROM 上是隐藏 API，构造失败会静默退回原列表，
     * 宿主包就露出来了）。原地不可写时再走重建。</p>
     */
    private static Object filterInstalled(Object result) {
        if (result == null) {
            return null;
        }
        try {
            Object listObj = result.getClass().getMethod("getList").invoke(result);
            if (!(listObj instanceof java.util.List)) {
                return result;
            }
            String host = Engine.context() != null
                    ? Engine.context().getPackageName() : null;
            if (host == null) {
                return result;
            }
            String target = CloneConfig.target();
            @SuppressWarnings("unchecked")
            java.util.List<Object> list = (java.util.List<Object>) listObj;

            boolean removed = false;
            try {
                for (int i = list.size() - 1; i >= 0; i--) {
                    Object o = list.get(i);
                    if (host.equals(packageOf(o))) {
                        list.remove(i);
                        removed = true;
                    }
                }
            } catch (Throwable immutable) {
                removed = false;
            }
            // 目标条目对齐：uid / dataDir / nativeLibraryDir 与 getPackageInfo 一致。
            for (Object o : list) {
                if (target != null && target.equals(packageOf(o))) {
                    ApkLoader.alignApplicationInfo(o);
                }
            }
            if (removed) {
                if (INSTALL_FILTER_LOGGED.compareAndSet(false, true)) {
                    Log.i(TAG, "installed list filtered: host removed, size=" + list.size());
                }
                return result;
            }
            if (!containsPackage(list, host)) {
                return result;
            }
            java.util.ArrayList<Object> kept = new java.util.ArrayList<>(list.size());
            for (Object o : list) {
                if (!host.equals(packageOf(o))) {
                    kept.add(o);
                }
            }
            java.lang.reflect.Constructor<?> ctor = Class
                    .forName("android.content.pm.ParceledListSlice")
                    .getConstructor(java.util.List.class);
            Object slice = ctor.newInstance(kept);
            if (INSTALL_FILTER_LOGGED.compareAndSet(false, true)) {
                Log.i(TAG, "installed list filtered: rebuilt, size=" + kept.size());
            }
            return slice;
        } catch (Throwable t) {
            Log.w(TAG, "installed list filter failed", t);
            return result;
        }
    }

    private static String packageOf(Object o) {
        if (o instanceof android.content.pm.PackageInfo) {
            return ((android.content.pm.PackageInfo) o).packageName;
        }
        if (o instanceof android.content.pm.ApplicationInfo) {
            return ((android.content.pm.ApplicationInfo) o).packageName;
        }
        return null;
    }

    private static boolean containsPackage(java.util.List<Object> list, String pkg) {
        for (Object o : list) {
            if (pkg.equals(packageOf(o))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 包装 {@code getActivityClientController()} 返回的
     * IActivityClientController（A14+ Activity.finish/生命周期上报的真实通道）。
     * 老系统没有该接口时原样返回，宿主进程行为不变。
     */
    private static final java.util.concurrent.atomic.AtomicBoolean REENTRY_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    private static final java.util.concurrent.atomic.AtomicBoolean INSTALL_FILTER_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * getContentProvider 递归重入深度（进程级计数器）。
     *
     * <p>使用进程级原子计数器而非 ThreadLocal：AIDL binder 回调可能在不同
     * 线程上触发 acquireProvider，ThreadLocal 跨线程归零会漏掉重入检测，
     * 导致无限递归直到 StackOverflowError。</p>
     */
    private static final java.util.concurrent.atomic.AtomicInteger PROVIDER_DEPTH =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private static Object wrapClientController(Object origin) {
        if (origin == null) {
            return null;
        }
        try {
            Class<?> iface = Class.forName("android.app.IActivityClientController");
            if (!iface.isInstance(origin)) {
                return origin;
            }
            return Proxy.newProxyInstance(iface.getClassLoader(),
                    new Class<?>[]{iface}, new ClientControllerHandler(origin));
        } catch (Throwable t) {
            Log.w(TAG, "wrap client controller failed", t);
            return origin;
        }
    }

    /** IActivityClientController 代理：finish 类调用补 finish trace，其余透传。 */
    static final class ClientControllerHandler extends ServiceCacheHook.BlockadeHandler {

        ClientControllerHandler(Object origin) {
            super("activity_client", origin);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (isTaskFinishMethod(name) && CloneConfig.enabled()) {
                AmIntentPolicy.logFinishTrace("client:" + name);
            }
            return super.invoke(proxy, method, args);
        }
    }
}
