package com.minimundo.next.core;

import android.content.ComponentName;
import android.content.Intent;
import android.util.Log;

import com.minimundo.next.clone.ApkLoader;
import com.minimundo.next.clone.CloneConfig;
import com.minimundo.next.clone.IntentRedirector;
import com.minimundo.next.clone.NativeLibs;
import com.minimundo.next.clone.ProviderRegistry;
import com.minimundo.next.clone.Reflect;
import com.minimundo.next.clone.ServiceAllocator;

/**
 * AMS 代理层的无状态 Intent/包名/authority 改写策略（从 {@link AmHook} 拆出）。
 *
 * <p>本类只做参数改写判定与执行；代理挂载、Singleton 直换与 invoke 分发骨架
 * 留在 {@link AmHook}。所有方法均为静态纯函数，便于单测覆盖。</p>
 */
final class AmIntentPolicy {

    private static final String TAG = "MiniMundo";

    /** finish/removeTask 轨迹日志上限（进程内），避免异常路径刷屏。 */
    private static final java.util.concurrent.atomic.AtomicInteger sFinishTraces =
            new java.util.concurrent.atomic.AtomicInteger();

    /** real-paths 模式下"交给系统"的 authority（每个只记一次）。 */
    private static final java.util.Set<String> sRedirectSkips =
            java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    /**
     * 系统侧拒绝过的 authority：之后一律走占坑壳（进程内粘性）。
     *
     * <p>real-paths 模式先让系统按真实 provider 响应（360 jiagu 在
     * attachBaseContext 里查自身 provider 靠它拿真实 binder）。真实 provider
     * 若声明了自定义权限（multiaccount 的
     * {@code com.excelliance.multiaccount.assist}）或未导出，AMS 直接抛
     * SecurityException——这类 authority 回落占坑壳，且记住结论避免每次
     * 都先撞一次异常。</p>
     */
    private static final java.util.Set<String> sStubOnly =
            java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    /**
     * "Activity 刚建好就被销毁" 的发起方追踪。
     *
     * <p>系统侧销毁只有一个上游：本进程发起 finish/removeTask。日志里
     * {@code DestroyActivityItem} 只给 reason（app request / internal），说
     * 不出是哪一行代码造成的。这里在 AMS 代理上抓调用栈，能直接看到目标
     * 的类与方法（如 {@code com.dv.get.Main.onCreate}）或框架清理路径。</p>
     */
    static void logFinishTrace(String method) {
        if (sFinishTraces.incrementAndGet() > 16) {
            return;
        }
        StringBuilder sb = new StringBuilder("finish trace: ").append(method);
        int shown = 0;
        for (StackTraceElement e : Thread.currentThread().getStackTrace()) {
            String cls = e.getClassName();
            if ("java.lang.Thread".equals(cls)
                    || cls.startsWith("com.minimundo.next.core.AmHook")) {
                continue;
            }
            sb.append("\n    at ").append(cls).append('.').append(e.getMethodName())
                    .append(':').append(e.getLineNumber());
            if (++shown >= 14) {
                break;
            }
        }
        Log.i(TAG, sb.toString());
    }

    /**
     * {@code IActivityManager.checkPermission} 直接放行的权限（对齐 Joker
     * {@code jd} 的白名单）。
     *
     * <p>服务端按 (permission, pid, uid) 判定，pid/uid 是宿主，权限记录挂在
     * 目标包名下——两边不匹配，分身 app 自查短信/联系人/存储权限一律
     * {@code DENIED}，业务静默降级（读不到数据但不报错，表现为"功能在但空"）。
     * 这些权限只在分身场景放行，入口有 {@code CloneConfig.enabled()} 守卫。</p>
     */
    private static final String[] GRANTED_PERMISSIONS = {
            "android.permission.ACCOUNT_MANAGER",
            "android.permission.INTERACT_ACROSS_USERS",
            "android.permission.INTERACT_ACROSS_USERS_FULL",
            "android.permission.BACKUP",
            "android.permission.GET_APP_OPS_STATS",
            "android.permission.READ_DEVICE_CONFIG",
            "android.permission.SEND_SMS",
            "android.permission.READ_SMS",
            "android.permission.RECEIVE_SMS",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.READ_CONTACTS",
            "android.permission.WRITE_CONTACTS",
            "android.permission.READ_PHONE_STATE",
            "android.permission.BLUETOOTH",
            "android.permission.READ_MEDIA_AUDIO",
            "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_MEDIA_IMAGES",
    };

    private AmIntentPolicy() {
    }

    /**
     * {@code checkPermission} 是否直接给 GRANTED。
     *
     * <p>取参数里第一个 String（各 ROM 的 checkPermission 变体前导参数不同，
     * 权限名总是第一个字符串）。命中白名单、目标包名或
     * {@code com.google.android.*} 自定义权限（GCM 等历史签名权限）即放行，
     * 其余走真实服务端——不改写参数，避免把服务端的权限语义改坏。</p>
     */
    static boolean checkPermissionGranted(Object[] args) {
        if (args == null) {
            return false;
        }
        String first = null;
        for (Object a : args) {
            if (a instanceof String) {
                first = (String) a;
                break;
            }
        }
        if (first == null) {
            return false;
        }
        if (first.startsWith("com.google.android.")) {
            return true;
        }
        String target = CloneConfig.target();
        if (target != null && first.equals(target)) {
            return true;
        }
        for (String p : GRANTED_PERMISSIONS) {
            if (p.equals(first)) {
                return true;
            }
        }
        return false;
    }

    /** 是否是需要重定向的目标 Service 调用（start/stop/bind/unbind）。 */
    static boolean isServiceMethod(String name) {
        return "startService".equals(name) || "stopService".equals(name)
                || "bindService".equals(name) || "unbindService".equals(name)
                || "bindServiceInstance".equals(name);
    }

    /**
     * 目标 Service 的 {@code mClassName} 被换成占坑壳类名，但它的
     * {@code getPackageName()} 仍是目标包（{@link com.minimundo.next.clone.ContextIdentity}
     * 刻意保留 {@code mPackageName} 给 app 内部逻辑用）。
     *
     * <p>{@code Service.startForeground/stopForeground/stopSelf} 构造的
     * {@code ComponentName} 因此是「目标包 + 壳类名」，而 AMS 侧
     * {@code ServiceRecord} 是「宿主包 + 壳类名」。{@code ActiveServices}
     * 的 {@code findServiceLocked} 要求组件名与 token 同时命中，名字不等
     * 直接返回 null，整个调用被静默丢弃：前台服务不进入 foreground 状态，
     * 超时后抛 {@code ForegroundServiceDidNotStartInTimeException}；
     * {@code stopSelf} 同样失效。</p>
     *
     * <p>在 AMS 代理层把 ComponentName 的包名换回宿主即可命中 record，
     * 类名已由 {@code ServiceDispatcher.attachService} 换成壳类名。</p>
     */
    static void rewriteStubComponentName(Object[] args) {
        if (args == null || !CloneConfig.enabled()) {
            return;
        }
        String target = CloneConfig.target();
        android.content.Context host = Engine.context();
        if (target == null || host == null) {
            return;
        }
        String hostPkg = host.getPackageName();
        for (int i = 0; i < args.length; i++) {
            if (!(args[i] instanceof ComponentName)) {
                continue;
            }
            ComponentName cn = (ComponentName) args[i];
            if (target.equals(cn.getPackageName())
                    && cn.getClassName().startsWith(hostPkg + ".")) {
                args[i] = new ComponentName(hostPkg, cn.getClassName());
                Log.i(TAG, "ams service ComponentName -> " + hostPkg
                        + "/" + cn.getClassName());
            }
        }
    }

    /** 是否是需要改写 callerPackage 的广播注册调用。 */
    static boolean isReceiverMethod(String name) {
        return "registerReceiver".equals(name) || "registerReceiverWithFeature".equals(name);
    }

    /** 是否是需要改写 packageName 的 PendingIntent 申请调用。 */
    static boolean isIntentSenderMethod(String name) {
        return "getIntentSender".equals(name) || "getIntentSenderWithFeature".equals(name);
    }

    /**
     * callingPackage（args[1]）透传目标包名会触发 uid 归属校验：
     * "package X does not belong to uid Y"。统一改写成宿主包名
     * （对齐 Solo IntentRedirector）。
     */
    static void rewriteCallerPackage(Object[] args) {
        if (args == null || args.length < 2 || !(args[1] instanceof String)) {
            return;
        }
        String pkg = (String) args[1];
        android.content.Context host = Engine.context();
        if (host == null || pkg == null || pkg.equals(host.getPackageName())) {
            return;
        }
        String hostPkg = host.getPackageName();
        args[1] = hostPkg;
        Log.i(TAG, "ams caller package rewrite: " + pkg + " -> " + hostPkg);
    }

    /**
     * 授权引导兜底：目标 app（内部虚拟 Context 的包名可能为空）发起
     * "所有文件访问权限"授权跳转时 data 为 package:（空包名），
     * 系统设置解析不到包名，会退化为全 app 列表页，用户授权后目标侧
     * 检测依旧失败。
     * data 包名为空或等于目标包名（设置页没有该包）时一律补成宿主包名，
     * 设置页直接打开宿主的授权开关；引擎侧 AppOps 查询经桥改写后即可过检。
     */
    static void fixManageStorageIntent(Object[] args) {
        if (args == null || !CloneConfig.enabled()) {
            return;
        }
        android.content.Context host = Engine.context();
        if (host == null) {
            return;
        }
        String hostPkg = host.getPackageName();
        if (hostPkg == null || hostPkg.isEmpty()) {
            return;
        }
        String target = CloneConfig.target();
        for (Object arg : args) {
            if (arg instanceof android.content.Intent) {
                fixManageStorageOne((android.content.Intent) arg, target, hostPkg);
            } else if (arg instanceof android.content.Intent[]) {
                // startActivities 的 Intent[] 每条都要处理。
                for (android.content.Intent in : (android.content.Intent[]) arg) {
                    if (in != null) {
                        fixManageStorageOne(in, target, hostPkg);
                    }
                }
            }
        }
    }

    private static void fixManageStorageOne(android.content.Intent in, String target,
            String hostPkg) {
        String action = in.getAction();
        // 全局列表页没有 package data，改写无意义，直接放行。
        if (!"android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION".equals(action)
                && !"android.settings.APPLICATION_DETAILS_SETTINGS".equals(action)) {
            return;
        }
        android.net.Uri data = in.getData();
        String pkg = data != null ? data.getSchemeSpecificPart() : null;
        if ((pkg == null || pkg.trim().isEmpty())
                || (target != null && target.equals(pkg))) {
            in.setData(android.net.Uri.parse("package:" + hostPkg));
            Log.i(TAG, "manage storage intent: data pkg " + pkg + " -> " + hostPkg);
        }
    }

    /**
     * 扫描参数找指向目标包的 Service Intent，重定向为占坑壳 Intent（真实目标
     * 负在 extra）；无匹配返回 null。
     */
    static Intent redirectServiceIntent(Object[] args) {
        if (args == null || !CloneConfig.enabled()) {
            return null;
        }
        for (int i = 0; i < args.length; i++) {
            if (!(args[i] instanceof Intent)) {
                continue;
            }
            Intent stub = redirectServiceOne((Intent) args[i]);
            if (stub != null) {
                args[i] = stub;
                return stub;
            }
        }
        return null;
    }

    /** PendingIntent.getService/getForegroundService 的 Intent[] 参数。 */
    static void redirectServiceArray(Object[] args) {

        if (args == null || !CloneConfig.enabled()) {
            return;
        }
        for (int i = 0; i < args.length; i++) {
            if (!(args[i] instanceof Intent[])) {
                continue;
            }
            Intent[] arr = (Intent[]) args[i];
            for (int j = 0; j < arr.length; j++) {
                Intent stub = redirectServiceOne(arr[j]);
                if (stub != null) {
                    arr[j] = stub;
                }
            }
        }
    }

    private static Intent redirectServiceOne(Intent in) {
        if (in == null || IntentRedirector.isServiceStubIntent(in)) {
            return null;
        }
        android.content.Context host = Engine.context();
        if (host == null) {
            return null;
        }
        String target = CloneConfig.target();
        ComponentName cn = in.getComponent();
        if (cn == null || target == null || !target.equals(cn.getPackageName())) {
            return null;
        }
        Intent stub = IntentRedirector.redirectService(host, in);
        Log.i(TAG, "ams service redirect: " + cn.getClassName()
                + " -> " + stub.getComponent().getClassName());
        return stub;
    }

    /**
     * 把目标真实 authority 的 provider 请求改写到宿主占坑 authority。
     * 返回被改写的原始 authority（未改写返回 null）——调用方需把它恢复到
     * 返回的 Holder.info 上（见 {@link #restoreHolderAuthority}）。
     *
     * <p>已安装目标（real-paths 模式）跳过改写：目标包在系统侧有真实 provider
     * （真实进程里跑着），attach 阶段壳查自身 provider 直连系统才能拿到
     * 真实 binder——360 jiagu（{@code p.p fhb fail}）拿 stub 空 binder 就
     * 主动退出。沙箱模式维持 stub 重定向：系统侧没有该 authority 的真实
     * 注册，放行只会得到 Unknown authority。</p>
     *
     * <p>系统拒绝过的 authority 见 {@link #sStubOnly}，直接走占坑壳。</p>
     */
    static String rewriteProviderAuthority(Object[] args) {
        if (args == null || !CloneConfig.enabled()) {
            return null;
        }
        boolean installed = NativeLibs.installedPathsActive();
        for (int i = 0; i < args.length; i++) {
            if (!(args[i] instanceof String)) {
                continue;
            }
            String auth = (String) args[i];
            if (!ProviderRegistry.contains(auth) && !belongsToTarget(auth)) {
                continue;
            }
            if (installed && !sStubOnly.contains(auth)) {
                // 只有"导出且无自定义权限"的 provider 系统才可能放行。带权限或
                // 未导出的（multiaccount 的 PluginManagerProvider、staticslio 的
                // StaticDataContentProvider）必然 SecurityException，先撞一次
                // 只会把那一次异常抛给目标，multiaccount 直接静默退出。
                if (systemServable(auth)) {
                    if (sRedirectSkips.add(auth)) {
                        Log.i(TAG, "ams provider redirect skipped: " + auth
                                + " exported, let system serve real provider");
                    }
                    return null;
                }
                String stubForDenied = ProviderRegistry.stubAuthority(auth);
                args[i] = stubForDenied;
                Log.i(TAG, "ams provider redirect: " + auth + " -> " + stubForDenied
                        + " (installed target, provider not system-servable)");
                return auth;
            }
            String stub = ProviderRegistry.stubAuthority(auth);
            args[i] = stub;
            Log.i(TAG, "ams provider redirect: " + auth + " -> " + stub
                    + (installed ? " (sticky: system denied earlier)" : ""));
            return auth;
        }
        return null;
    }

    /**
     * 系统能否按真实 provider 响应：导出、且读权限为空。
     *
     * <p>AMS 在 {@code getContentProvider} 里按 provider 的 exported 与自定义
     * 权限判权，任一条不满足就抛 SecurityException。克隆进程的 uid 是宿主，
     * 目标自定义的 signature 权限永远拿不到。</p>
     */
    static boolean systemServable(String authority) {
        android.content.pm.ProviderInfo info = ProviderRegistry.info(authority);
        return systemServable(info);
    }

    /** 见 {@link #systemServable(String)}；{@code info} 为 null 视为不可用。 */
    static boolean systemServable(android.content.pm.ProviderInfo info) {
        if (info == null || !info.exported) {
            return false;
        }
        // 公共 SDK 的 ProviderInfo 没有 permission 字段：PackageParser 把清单里的
        // android:permission 同时写进 readPermission/writePermission。
        return info.readPermission == null;
    }

    /** authority 形如目标自有（含插件）包：{@code <目标包>.*}。 */
    static boolean belongsToTarget(String authority) {
        String target = CloneConfig.target();
        if (target == null || authority == null) {
            return false;
        }
        return authority.equals(target) || authority.startsWith(target + ".");
    }

    /**
     * 系统侧拒绝（SecurityException：真实 provider 声明了自定义权限或未导出）
     * 时把该 authority 记为占坑壳粘性路由，并改写本次参数供调用方重试。
     * 返回被改写的原始 authority（重试后需 restore Holder 上的 authority），
     * 不适用返回 null。
     *
     * <p>{@code cause} 为 null 表示 Holder 直接为 null（Blockade 把
     * SecurityException 兜成了 null），同样按"系统不可用"处理。</p>
     */
    static String fallbackToStub(Object[] args, Throwable cause) {
        if (args == null || !CloneConfig.enabled()) {
            return null;
        }
        if (cause != null && !(cause instanceof SecurityException)) {
            return null;
        }
        for (int i = 0; i < args.length; i++) {
            if (!(args[i] instanceof String)) {
                continue;
            }
            String auth = (String) args[i];
            if (!ProviderRegistry.contains(auth) && !belongsToTarget(auth)) {
                continue;
            }
            sStubOnly.add(auth);
            String stub = ProviderRegistry.stubAuthority(auth);
            args[i] = stub;
            Log.i(TAG, "ams provider redirect: " + auth + " -> " + stub
                    + " (system denied: "
                    + (cause != null ? cause.getMessage() : "holder null") + ")");
            return auth;
        }
        return null;
    }

    /**
     * 把 AMS 返回 Holder 上的 ProviderInfo.authority 恢复为目标原始 authority。
     * 客户端 installProvider 用 holder.info 给本进程占坑壳 attachInfo——info.authority
     * 若是占坑 authority，壳的 mAuthorities 就只含 stubN，随后 ContentResolver 发来的
     * 原始 authority uri 会被 validateIncomingAuthority 拒。
     * 恢复后壳的 mAuthorities 动态等于当次请求的原始 authority，uri 校验放行；
     * 壳查 ProviderRegistry 拿不到真实实例时返回 null cursor，属于预期容错路径。
     */
    static void restoreHolderAuthority(Object holder, String realAuth) {
        if (holder == null) {
            return;
        }
        try {
            Object info = Reflect.get(holder, "info");
            if (info instanceof android.content.pm.ProviderInfo
                    && !realAuth.equals(((android.content.pm.ProviderInfo) info).authority)) {
                ((android.content.pm.ProviderInfo) info).authority = realAuth;
                Log.i(TAG, "ams holder authority restore: " + realAuth);
            }
        } catch (Throwable t) {
            Log.w(TAG, "restore holder authority failed: " + t.getMessage());
        }
    }

    /**
     * PendingIntent 的 Intent[] 参数重定向。type 取自
     * {@code getIntentSender(type, ...)} 的 args[0]：
     * 1=activity、2=broadcast、4=service。广播没有对应占坑组件，
     * 保留原样（显式目标广播通常仍能由系统送达目标包，或由目标自行
     * 注册的 ReceiverProxy 接住）。
     */
    static void redirectPendingIntent(Object[] args) {
        if (args == null || args.length == 0 || !(args[0] instanceof Integer)
                || !CloneConfig.enabled()) {
            return;
        }
        int type = (Integer) args[0];
        // PendingIntent 的 type 常量是 @hide（IntentSender 里没有公开
        // 字段），这里用 AMS 协议值：1=activity、4=service。
        if (type == 1) {
            redirectGhostIntent(args);
        } else if (type == 4) {
            redirectServiceArray(args);
        }
    }

    /**
     * 扫描参数找指向目标包的 Intent，重定向为 stub Intent，返回重定向结果；
     * 无匹配返回 null。
     */
    static Intent redirectGhostIntent(Object[] args) {
        if (args == null) {
            return null;
        }
        for (int i = 0; i < args.length; i++) {
            // startActivities 的参数是 Intent[]，需要逐条重定向；
            // 漏掉会整组穿透到 AMS 并按目标包名安检。
            if (args[i] instanceof Intent[]) {
                Intent[] arr = (Intent[]) args[i];
                Intent first = null;
                for (int j = 0; j < arr.length && arr[j] != null; j++) {
                    Intent stub = redirectOne(arr[j]);
                    if (stub != null) {
                        arr[j] = stub;
                        if (first == null) {
                            first = stub;
                        }
                    }
                }
                if (first != null) {
                    return first;
                }
                continue;
            }
            if (!(args[i] instanceof Intent)) {
                continue;
            }
            Intent stub = redirectOne((Intent) args[i]);
            if (stub != null) {
                args[i] = stub;
                return stub;
            }
        }
        return null;
    }

    /**
     * getRunningServices/getRunningServiceControlPanel 返回值还原：占坑壳组件名
     * 换回目标组件名，process 里的宿主包名换回目标包名。系统返回的记录本身
     * （pid/uid/foreground 等）保持真实值。
     *
     * <p>目标 app 自查"我的服务是否在跑"、前台服务判断依赖组件名匹配；不还原
     * 会看到宿主包下的壳类，业务判断错位。</p>
     */
    @SuppressWarnings("unchecked")
    static Object rewriteRunningServices(Object result) {
        if (!(result instanceof java.util.List) || !CloneConfig.enabled()) {
            return result;
        }
        String target = CloneConfig.target();
        android.content.Context host = Engine.context();
        if (target == null || host == null) {
            return result;
        }
        String hostPkg = host.getPackageName();
        for (Object o : (java.util.List<Object>) result) {
            if (!(o instanceof android.app.ActivityManager.RunningServiceInfo)) {
                continue;
            }
            android.app.ActivityManager.RunningServiceInfo info =
                    (android.app.ActivityManager.RunningServiceInfo) o;
            ComponentName cn = info.service;
            if (cn != null && ServiceAllocator.isStubClass(cn.getClassName())) {
                String real = ServiceAllocator.targetForStub(cn.getClassName());
                if (real != null) {
                    info.service = new ComponentName(target, real);
                    Log.i(TAG, "running service restored: " + cn.flattenToShortString()
                            + " -> " + real);
                }
            }
            if (info.process != null && hostPkg != null && !hostPkg.equals(target)
                    && (info.process.equals(hostPkg) || info.process.startsWith(hostPkg + ":"))) {
                info.process = target + info.process.substring(hostPkg.length());
            }
        }
        return result;
    }

    /**
     * getRunningAppProcesses：把本进程条目的 processName 从宿主进程名还原成目标包名。
     *
     * <p>AMS 返回的 {@code RunningAppProcessInfo.processName} 是宿主真实进程名
     * （{@code com.minimundo.next:target}），目标 app 按包名比对会判定自己不在
     * 运行、或不是主进程，进而走从属运行时分支。{@code mBoundApplication.processName}
     * 的改写只影响 {@code Process.myProcessName()} / {@code ActivityThread.currentProcessName()}，
     * 覆盖不到本接口，必须在这里单独还原。</p>
     *
     * <p>只改 pid 等于本进程的那一条，其它进程（含宿主自身）原样返回。</p>
     */
    static Object rewriteRunningProcessName(Object result, String target) {
        if (!(result instanceof java.util.List) || target == null) {
            return result;
        }
        int myPid = android.os.Process.myPid();
        for (Object o : (java.util.List<Object>) result) {
            if (!(o instanceof android.app.ActivityManager.RunningAppProcessInfo)) {
                continue;
            }
            android.app.ActivityManager.RunningAppProcessInfo info =
                    (android.app.ActivityManager.RunningAppProcessInfo) o;
            if (info.pid == myPid) {
                if (!target.equals(info.processName)) {
                    info.processName = target;
                }
                // pkgList / uid 同样指向本进程真实归属。只改 processName 时，
                // 目标读 info.pkgList 仍看到宿主包名（多开判定常用这一条）。
                info.pkgList = new String[]{target};
                info.uid = android.os.Process.myUid();
            }
        }
        return result;
    }

    /**
     * 任务查询（getAppTasks / getTasks）：callingPackage 必须换成宿主包名。
     *
     * <p>AMS 的 {@code getAppTasks(callingPackage, userId)} 会校验
     * "callingPackage 是否属于调用方 uid"。克隆进程 uid 是宿主的，包名却被
     * 目标侧 Context 报成目标包，校验直接抛
     * {@code SecurityException: package=com.luna.music does not belong to uid=18838}。
     * Mira 的冷启动校验（CheckColdStartValidTask）拿不到任务列表就判成
     * "版本不安全"不加载界面。</p>
     *
     * <p>入参换成宿主后列表能正常返回，但条目里仍是宿主组件名，所以返回时
     * 再把包名换回目标，保持目标侧看到的世界自洽。</p>
     */
    static void rewriteTaskCaller(Object[] args) {
        if (args == null || args.length < 1 || !(args[0] instanceof String)) {
            return;
        }
        android.content.Context host = Engine.context();
        if (host == null) {
            return;
        }
        String pkg = (String) args[0];
        String hostPkg = host.getPackageName();
        if (pkg == null || hostPkg == null || pkg.equals(hostPkg)) {
            return;
        }
        args[0] = hostPkg;
        Log.i(TAG, "ams task caller rewrite: " + pkg + " -> " + hostPkg);
    }

    /** 任务列表返回值的包名还原：宿主包 -> 目标包（组件名保持不变）。 */
    static Object rewriteTaskPackages(Object result) {
        if (!(result instanceof java.util.List) || !CloneConfig.enabled()) {
            return result;
        }
        String target = CloneConfig.target();
        android.content.Context host = Engine.context();
        if (target == null || host == null) {
            return result;
        }
        String hostPkg = host.getPackageName();
        if (hostPkg == null || hostPkg.equals(target)) {
            return result;
        }
        for (Object o : (java.util.List<?>) result) {
            if (o instanceof android.app.ActivityManager.RecentTaskInfo) {
                android.app.ActivityManager.RecentTaskInfo info =
                        (android.app.ActivityManager.RecentTaskInfo) o;
                info.baseActivity = retarget(info.baseActivity, hostPkg, target);
                info.topActivity = retarget(info.topActivity, hostPkg, target);
                info.origActivity = retarget(info.origActivity, hostPkg, target);
                // realActivity 在新 SDK 上是隐藏字段，走反射读写。
                Object real = Reflect.get(info, "realActivity");
                if (real instanceof ComponentName) {
                    Reflect.set(info, "realActivity",
                            retarget((ComponentName) real, hostPkg, target));
                }                if (info.baseIntent != null) {
                    ComponentName cn = info.baseIntent.getComponent();
                    ComponentName moved = retarget(cn, hostPkg, target);
                    if (moved != null && moved != cn) {
                        info.baseIntent.setComponent(moved);
                    }
                }
            }
        }
        return result;
    }

    private static ComponentName retarget(ComponentName cn, String hostPkg, String target) {
        if (cn == null || !hostPkg.equals(cn.getPackageName())) {
            return cn;
        }
        return new ComponentName(target, cn.getClassName());
    }

    /** getRunningServiceControlPanel(ComponentName) 入参：目标组件 -> 占坑壳组件。 */
    static void redirectControlPanelComponent(Object[] args) {
        if (args == null || !CloneConfig.enabled()) {
            return;
        }
        String target = CloneConfig.target();
        android.content.Context host = Engine.context();
        if (target == null || host == null) {
            return;
        }
        for (int i = 0; i < args.length; i++) {
            if (!(args[i] instanceof ComponentName)) {
                continue;
            }
            ComponentName cn = (ComponentName) args[i];
            if (!target.equals(cn.getPackageName())) {
                continue;
            }
            String stub = ServiceAllocator.stubFor(cn.getClassName());
            if (stub == null) {
                continue;
            }
            args[i] = new ComponentName(host.getPackageName(), stub);
            Log.i(TAG, "control panel component -> " + stub);
        }
    }

    private static Intent redirectOne(Intent in) {
        ComponentName cn = in.getComponent();
        // 单插件克隆模式：目标 app 自己的 Activity 启动换成占坑壳，由事务桥在
        // 抵达 ActivityThread 前还原（见 clone.IntentRedirector）。非 Activity
        // 组件（receiver/service/PendingIntent 里的广播目标）保持原样：换成
        // Activity 壳会凭空拉起页面，广播本身也丢了。
        if (cn != null && CloneConfig.enabled()
                && cn.getPackageName().equals(CloneConfig.target())) {
            Intent stub = IntentRedirector.redirectIfActivity(Engine.context(), in);
            if (stub == null) {
                return null;
            }
            Log.i(TAG, "ams clone redirect: " + cn.flattenToShortString()
                    + " -> " + stub.getComponent().getClassName());
            CloneConfig.noteTargetActivityStart();
            return stub;
        }
        return null;
    }
}
