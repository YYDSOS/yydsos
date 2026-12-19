package com.minimundo.next.core;

import android.os.IBinder;
import android.os.IInterface;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;

/**
 * ServiceManager.sCache 换绑（Mundo db0 复刻）。
 *
 * <p>Mundo 做法：反射拿 {@code ServiceManager.sCache} 静态 Map，
 * 用装饰 IBinder 直接 {@code put} 覆盖重点服务条目——客户端
 * {@code getService} 先查缓存即命中代理，之后 {@code $Stub.asInterface}
 * 的 {@code queryLocalInterface} 短路到 Java 层 IInterface 代理。
 * 相比代理 ServiceManager 根（Engine 路线），换缓存值的方法零缓存税：
 * 每个缓存路径读到的就是代理本身。</p>
 */
public final class ServiceCacheHook {

    private static final String TAG = "MiniMundo";

    /**
     * 重点服务 -> 接口类全名（运行时解析，ROM 缺接口则跳过）。
     * 名单单一来源：{@link ServiceManagerHook} 的拦截名单由本表派生，
     * 新增服务只改这里，避免两份名单漂移出拦截缺口。
     */
    static final String[][] SERVICES = {
            {"activity", "android.app.IActivityManager"},
            {"activity_task", "android.app.IActivityTaskManager"},
            {"package", "android.content.pm.IPackageManager"},
            {"jobscheduler", "android.app.job.IJobScheduler"},
            {"notification", "android.app.INotificationManager"},
            {"appops", "android.app.IAppOpsService"},
            // AOSP 33 起 IAppWidgetService 迁到 com.android.internal.appwidget。
            // 老 ROM 回退 android.appwidget，避免接口类找不到后拿到裸 binder。
            {"appwidget", "com.android.internal.appwidget.IAppWidgetService"},
            // 修正：键必须是客户端真实查询名。AOSP 服务名是
            // "telephony.registry"（点分，Context.TELEPHONY_REGISTRY_SERVICE），
            // 若键与客户端查询名不一致，put 进 sCache 后 getService 永远
            // miss，TelephonyManager 会拿到真 binder 并因归属校验失败循环崩溃。
            {"telephony.registry", "com.android.internal.telephony.ITelephonyRegistry"},
            {"locale", "android.app.ILocaleManager"},
            {"content", "android.content.IContentService"},
            {"clipboard", "android.content.IClipboard"},
            {"phone", "com.android.internal.telephony.ITelephony"},
            // 电源 / Wi-Fi / 电话等基础服务。
            {"power", "android.os.IPowerManager"},
            {"wifi", "android.net.wifi.IWifiManager"},
            {"ions", "com.android.internal.telephony.IOns"},
            {"isub", "com.android.internal.telephony.ISub"},
            {"iphonesubinfo", "com.android.internal.telephony.IPhoneSubInfo"},
            {"user", "android.os.IUserManager"},
            {"shortcut", "android.content.pm.IShortcutService"},
            // 账号域换绑。目标 app 的 AccountManager 调用经本代理：读操作
            // （getAccounts/getAuthToken/getUserData 等）失败时由 Blockade 给
            // 合法空值而非 SecurityException（宿主 uid 冒充目标包名在真
            // AccountManagerService 上必然被拒），写操作穿透。Account[]/null
            // 等默认值由 Blockade 类型默认覆盖。
            {"account", "android.accounts.IAccountManager"},
            // 外部存储卷换绑。A14 Environment.getExternalStorageDirectory
            // = getExternalDirs[0] = StorageManager.getVolumeList 的 binder
            // 结果（不读环境变量）——改写主卷 VolumeInfo.path 为沙箱根后，
            // Java 层所有 Environment.buildXXX(root) 拼出的外部路径全部落沙箱，
            // 堵住 app 硬编码 root 拼路径的越界面。obb/com.<壳> 路径自带宿主
            // 包名，StorageManagerService 的 mkdirs 归属校验天然通过。
            {"mount", "android.os.storage.IStorageManager"},
            // 输入法拉不起 + 输入框卡顿：IMMS.startInputOrWindowGainedFocus 校验
            // EditorInfo.packageName 与调用 uid 归属，插件包名被拒
            // （InputBindResult{ERROR_INVALID_PACKAGE_NAME}），IME 拉不起后
            // UI 层反复重试卡主线程。桥接后 PackageArgs 的 FIELD_SPECS 把
            // EditorInfo.packageName 改写为宿主。
            {"input_method", "com.android.internal.view.IInputMethodManager"},
            // Autofill startSession 带插件包名会被服务端 checkPackage
            // 拒绝并静默丢弃 promise，导致登录页同步等待超时。桥接后
            // 通用包名改写让 session 正常建立。
            {"autofill", "android.view.autofill.IAutoFillManager"},
            // AlarmManager——XMPushService 等推送 SDK 的 set/setExact
            // 首参 packageName 过服务端"包名+uid"校验，目标包名挂宿主 uid
            // 直接 SecurityException。
            // 必须三层齐活：本表换绑 sCache + handlerFor 的 PackageRewrite
            // Handler + ServiceManagerHook.NAMES（AlarmManager 构造走
            // ServiceManager.getService，无静态单例，sCache 层拦截不到的那段
            // 由 IServiceManager 代理补上）。
            {"alarm", "android.app.IAlarmManager"},
            // 媒体会话——MediaSessionService.createSession 按"包名+uid"
            // 校验调用方归属，目标包名挂宿主 uid 会被拒
            // （"packageName does not belong to the calling uid"），
            // 媒体通知/耳机控制随之失效。
            {"media_session", "android.media.session.ISessionManager"},
            // 以下按 Pulse 的服务覆盖表（`w41.d` 调用点）逐条补齐。这些服务
            // 全部带"包名+uid 归属"校验或按调用方缓存结果：目标包名挂宿主 uid
            // 时，轻则拿到宿主的账号/权限/网络状态，重则 SecurityException 直接
            // 让 SDK 初始化失败。接口类名取 android-all（SDK37）实测存在的那个；
            // forName 失败时条目静默跳过，不会引入回归。
            {"display", "android.hardware.display.IDisplayManager"},
            {"bluetooth_manager", "android.bluetooth.IBluetoothManager"},
            {"nfc", "android.nfc.INfcAdapter"},
            {"audio", "android.media.IAudioService"},
            {"connectivity", "android.net.IConnectivityManager"},
            {"device_policy", "android.app.admin.IDevicePolicyManager"},
            {"location", "android.location.ILocationManager"},
            {"wallpaper", "android.app.IWallpaperManager"},
            {"uimode", "android.app.IUiModeManager"},
            {"statusbar", "com.android.internal.statusbar.IStatusBarService"},
            // 振动器：A12 起拆成 IVibratorManagerService（vibrator_manager），
            // 老版本是 IVibratorService（vibrator），两个查询名都要在。
            {"vibrator_manager", "android.os.IVibratorManagerService"},
            {"permission_checker", "android.permission.IPermissionChecker"},
            {"permissionmgr", "android.permission.IPermissionManager"},
            {"legacy_permission", "android.permission.ILegacyPermissionManager"},
            {"hardware_properties", "android.os.IHardwarePropertiesManager"},
            {"companiondevice", "android.companion.ICompanionDeviceManager"},
            {"device_identifiers", "android.os.IDeviceIdentifiersPolicyService"},
            {"storagestats", "android.app.usage.IStorageStatsManager"},
            {"auth", "android.hardware.biometrics.IAuthService"},
            {"vpn_management", "android.net.IVpnManager"},
            {"domain_verification",
                    "android.content.pm.verify.domain.IDomainVerificationManager"},
    };

    /** 接口类改名后的旧包名回退链（新名 forName 失败时尝试）。 */
    private static final java.util.Map<String, String> IFACE_FALLBACKS = new java.util.HashMap<>();

    /** 已打过成功日志的服务名。 */
    private static final java.util.Set<String> BRIDGED_LOGGED =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /**
     * 已桥接代理按服务名缓存——系统 trim（onTrimMemory）会清空
     * ContextImpl.mServiceCache，之后每个 getService 都走一遍
     * asInterface + Proxy.newProxyInstance（动态类生成，开销最重）+
     * retargetStatic（Class.forName + Field 查找）。缓存频繁重建时日志会
     * 持续刷屏并拖慢热路径。系统服务 binder
     * （system_server 侧）进程内恒有效，同一服务名的 origin 不变，复用
     * 同一代理实例语义等价。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, IInterface> sBridged =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** retargetStatic 反射元数据缓存（Class 查找只做一次）。 */
    private static final java.util.concurrent.ConcurrentHashMap<String, Class<?>> sTargetClasses =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 同线程重入标记。retarget 写字段时若触发客户端重建（IME 实例缓存
     * 重建会回调 getSystemService），会再次回到 bridgedInterface；代理缓存
     * 通常已就位，但缓存写入与字段写入之间的窗口仍可能成环，这里按服务名
     * 显式挡住，重入的一侧直接返回已建好的代理。
     */
    private static final ThreadLocal<java.util.Set<String>> sRetargeting =
            new ThreadLocal<java.util.Set<String>>() {
                @Override
                protected java.util.Set<String> initialValue() {
                    return new java.util.HashSet<>();
                }
            };

    static {
        IFACE_FALLBACKS.put("com.android.internal.appwidget.IAppWidgetService",
                "android.appwidget.IAppWidgetService");
    }

    private ServiceCacheHook() {
    }

    public static void install() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Field f = sm.getDeclaredField("sCache");
            f.setAccessible(true);
            Object cache = f.get(null);
            if (!(cache instanceof Map)) {
                Log.e(TAG, "sCache not a map, hook disabled");
                return;
            }
            Map<String, IBinder> map = (Map<String, IBinder>) cache;
            for (String[] svc : SERVICES) {
                // 换绑键必须是客户端真实查询名（getService 的入参）。部分 ROM
                // 用无点别名发布 telephony registry（telephonyregistry），此时
                // 原键 getRawService 拿不到 binder，需改用别名作 sCache 键，
                // 否则换绑条目永远 miss。
                String key = svc[0];
                IBinder orig = getRawService(key);
                if (orig == null && "telephony.registry".equals(key)) {
                    key = "telephonyregistry";
                    orig = getRawService(key);
                }
                if (orig == null) {
                    Log.w(TAG, "no binder for " + svc[0] + ", skip");
                    continue;
                }
                map.put(key, wrap(key, orig, svc[1]));
                Log.i(TAG, "sCache[" + key + "] rebound");
            }
            // StorageManager.sStorageManager Singleton——zygote preload
            // 期已实例化原始 binder，sCache 换绑够不到它（Environment 卷列表
            // 走这条缓存，不清理会导致 root 仍是真实路径）。
            // 清空 mInstance 让下次 get 重建 → ServiceManager.getService
            // → 命中上面的 storage 代理 → 卷改写对 Environment 生效。
            try {
                Class<?> smClass = Class.forName("android.os.storage.StorageManager");
                Field sf = smClass.getDeclaredField("sStorageManager");
                sf.setAccessible(true);
                Object singleton = sf.get(null);
                if (singleton != null) {
                    com.minimundo.next.clone.Reflect.set(singleton, "mInstance", null);
                    Log.i(TAG, "StorageManager.sStorageManager cache cleared");
                }
            } catch (Throwable t) {
                Log.w(TAG, "sStorageManager clear failed", t);
            }
            // 进程级静态缓存直连绕过——这两个字段若在 hook 安装前初始化，
            // 会固化原始 binder，之后 getService 永远命中旧值，栈里也没有
            // 桥帧（如 TaskScheduler 线程直连 getAppWidgetIds 抛
            // "does not belong to"）。置空强制重建走 sCache 代理。
            try {
                Class<?> awm = Class.forName("android.appwidget.AppWidgetManager");
                // 走 Reflect.findField：miss 结果按"类#字段"缓存，Honor
                // MagicOS 等字段名不同的 ROM 上不再每个进程抛一次
                // NoSuchFieldException 并打一串栈（日志里 200+ 次）。
                java.lang.reflect.Field awf =
                        com.minimundo.next.clone.Reflect.findField(awm, "sService");
                if (awf != null) {
                    awf.set(null, null);
                    Log.i(TAG, "AppWidgetManager.sService cleared");
                }
            } catch (Throwable t) {
                // 字段存在但不可写等异常：sCache 代理层换绑已兜住，降噪为 verbose。
                Log.v(TAG, "AppWidgetManager cache clear failed", t);
            }
            try {
                java.lang.reflect.Field crf = android.content.ContentResolver.class
                        .getDeclaredField("sContentService");
                crf.setAccessible(true);
                crf.set(null, null);
                Log.i(TAG, "ContentResolver.sContentService cleared");
            } catch (Throwable t) {
                Log.w(TAG, "sContentService clear failed", t);
            }
        } catch (Throwable t) {
            Log.e(TAG, "install failed", t);
        }
    }

    private static IBinder getRawService(String name) {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Object r = sm.getMethod("getService", String.class).invoke(null, name);
            if (r == null && "telephony.registry".equals(name)) {
                // 部分 ROM 用下划线名发布（与 之前的旧键同名）
                r = sm.getMethod("getService", String.class).invoke(null, "telephonyregistry");
            }
            return (IBinder) r;
        } catch (Throwable t) {
            return null;
        }
    }

    private static IBinder wrap(final String name, final IBinder orig, final String ifaceName) {
        return (IBinder) Proxy.newProxyInstance(IBinder.class.getClassLoader(),
                new Class<?>[]{IBinder.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        if ("queryLocalInterface".equals(method.getName())) {
                            return bridgedInterface(name, orig, ifaceName);
                        }
                        try {
                            return method.invoke(orig, args);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause() != null ? e.getCause() : e;
                        }
                    }
                });
    }

    private static IInterface bridgedInterface(String name, IBinder orig, String ifaceName) {
        // 同服务名复用已建代理（见 sBridged 注释）。命中即省掉
        // descriptor IPC + Class.forName + asInterface + newProxyInstance
        // + retargetStatic 整链。
        IInterface cached = sBridged.get(name);
        if (cached != null) {
            return cached;
        }
        try {
            // descriptor 是 binder 服务端声明的接口真名。ROM 改名类问题
            // 优先按
            // descriptor 解析，硬编码表只做回退——日志 appops 桥
            // Class.forName("android.app.IAppOpsService") CNF，说明该 ROM 上
            // 接口真名与 AOSP 不同，descriptor 才是真相。
            String desc = null;
            try {
                desc = orig.getInterfaceDescriptor();
            } catch (Throwable ignored) {
            }
            Class<?> iface = null;
            String resolved = ifaceName;
            if (desc != null) {
                try {
                    iface = Class.forName(desc);
                    resolved = desc;
                } catch (ClassNotFoundException descMiss) {
                    // descriptor 指向的类客户端不可见（ROM 私有扩展），回退硬编码表。
                }
            }
            if (iface == null) {
                try {
                    iface = Class.forName(ifaceName);
                } catch (ClassNotFoundException e) {
                    String fallback = IFACE_FALLBACKS.get(ifaceName);
                    if (fallback == null) {
                        throw e;
                    }
                    iface = Class.forName(fallback);
                    resolved = fallback;
                }
            }
            Class<?> stub = Class.forName(resolved + "$Stub");
            Object origin = stub.getMethod("asInterface", IBinder.class).invoke(null, orig);
            // 桥接成功日志按服务名只打一次，避免高频 getService 时
            // 日志 IO 成为运行时开销。
            if (BRIDGED_LOGGED.add(name)) {
                if (desc != null && !desc.equals(resolved)) {
                    Log.i(TAG, "bridged " + name + " -> " + resolved + " (desc=" + desc + ")");
                } else {
                    Log.i(TAG, "bridged " + name + " -> " + resolved);
                }
            }
            IInterface proxy = (IInterface) Proxy.newProxyInstance(iface.getClassLoader(),
                    new Class<?>[]{iface},
                    handlerFor(name, origin));
            // 先入缓存再重指：retarget 的目标字段本身可能已被客户端读取，
            // 写入时的任何回调（IME 实例重建、Manager 构造）都可能再次
            // getService 回到这里；缓存必须先就位，否则同线程无限递归。
            sBridged.put(name, proxy);
            // 官方对齐（c51/c61/p31）：换绑 sCache 之外，还要把 Manager 类的静态
            // 缓存字段指到代理，否则已初始化的 Manager 持有旧 binder。
            retargetStatic(name, proxy);
            return proxy;
        } catch (Throwable t) {
            Log.w(TAG, "bridge " + name + " failed", t);
            return orig.queryLocalInterface(ifaceName);
        }
    }

    /** 静态缓存重指：ContentResolver.sContentService / NotificationManager.sService / Toast.sService / AppOpsManager.sService。 */
    private static void retargetStatic(String name, IInterface proxy) {
        java.util.Set<String> active = sRetargeting.get();
        if (!active.add(name)) {
            // 同线程重入（写字段触发客户端重建又回到 getService）：外层
            // 已经在写，这一层直接返回，断开递归。
            return;
        }
        try {
            retargetStaticInner(name, proxy);
        } finally {
            active.remove(name);
        }
    }

    private static void retargetStaticInner(String name, IInterface proxy) {
        String[][] target = null;
        if ("content".equals(name)) {
            target = new String[][]{{"android.content.ContentResolver", "sContentService"}};
        } else if ("notification".equals(name)) {
            target = new String[][]{
                    {"android.app.NotificationManager", "sService"},
                    {"android.widget.Toast", "sService"},
            };
        } else if ("appops".equals(name)) {
            // AppOpsManager.sService 若已被初始化（isExternalStorageManager
            // 等早期查询会触发），静态字段会持有未桥接的原始 binder，
            // 导致后续归属校验失败，必须重指。
            target = new String[][]{{"android.app.AppOpsManager", "sService"}};
        } else if ("input_method".equals(name)) {
            // A14 把 IME 的全局 binder 挪到 IInputMethodManagerGlobalInvoker
            // 的静态 sServiceCache（Pulse aw0 同构）：缓存命中时不经过
            // ServiceManager，必须直接重指，否则目标拿原始 binder 调 IME。
            target = new String[][]{{
                    "android.view.inputmethod.IInputMethodManagerGlobalInvoker",
                    "sServiceCache"}};
            retargetImeInstance(proxy);
        } else if ("mount".equals(name)) {
            // StorageManager.getService 的静态缓存重指（字段在部分
            // 版本不存在时静默跳过）。
            target = new String[][]{{"android.os.storage.StorageManager", "sStorageManager"}};
        }
        if (target == null) {
            return;
        }
        for (String[] t : target) {
            try {
                // Class + Field 元数据走共享缓存（Reflect 的 miss 也缓存）：
                // 系统 trim 清空 mServiceCache 后每次 getService 都会重跑
                // retarget，Honor 等 ROM 上不存在的字段（AppWidgetManager.sService）
                // 不再反复抛 NoSuchFieldException。成功日志按"类.字段"只打一次。
                Class<?> owner = sTargetClasses.get(t[0]);
                if (owner == null) {
                    owner = Class.forName(t[0]);
                    sTargetClasses.put(t[0], owner);
                }
                java.lang.reflect.Field f = com.minimundo.next.clone.Reflect.findField(owner, t[1]);
                if (f == null) {
                    continue;
                }
                f.set(null, proxy);
                String key = t[0] + "#" + t[1];
                if (BRIDGED_LOGGED.add(key)) {
                    Log.i(TAG, t[0].substring(t[0].lastIndexOf('.') + 1) + "." + t[1] + " retargeted");
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** 老版本没有全局 IME 静态缓存，binder 挂在 InputMethodManager 实例的 mService 上。 */
    private static void retargetImeInstance(IInterface proxy) {
        // 只能读 ContextImpl.mServiceCache 里已有的实例。走
        // getSystemService(INPUT_METHOD_SERVICE) 会触发 IME 重建，而重建
        // 内部调用 IInputMethodManagerGlobalInvoker.getService，正好回到
        // 正在执行的桥接链上——实测造成同线程无限递归，主线程卡死。
        try {
            android.content.Context host = Engine.context();
            if (host == null) {
                return;
            }
            Object imm = findCachedInstance(host, "android.view.inputmethod.InputMethodManager");
            if (imm == null) {
                return;
            }
            java.lang.reflect.Field f =
                    com.minimundo.next.clone.Reflect.findField(imm.getClass(), "mService");
            if (f != null) {
                f.set(imm, proxy);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 只读 ContextImpl.mServiceCache，不做任何会重建服务的调用。 */
    private static Object findCachedInstance(android.content.Context ctx, String className) {
        Object impl = com.minimundo.next.clone.ContextIdentity.unwrap(ctx);
        if (impl == null) {
            return null;
        }
        Object cache = com.minimundo.next.clone.Reflect.get(impl, "mServiceCache");
        if (cache instanceof Object[]) {
            for (Object slot : (Object[]) cache) {
                if (slot != null && className.equals(slot.getClass().getName())) {
                    return slot;
                }
            }
        } else if (cache instanceof java.util.Map) {
            for (Object slot : ((java.util.Map<?, ?>) cache).values()) {
                if (slot != null && className.equals(slot.getClass().getName())) {
                    return slot;
                }
            }
        }
        return null;
    }

    /** 按服务名下发对应拦截处理器（默认纯透传 + Blockade 兜底）。 */
    private static InvocationHandler handlerFor(String name, Object origin) {
        if ("jobscheduler".equals(name)) {
            return new JobSchedulerHandler(name, origin);
        }
        if ("mount".equals(name)) {
            return new StorageVolumeHandler(name, origin);
        }
        // 定位服务走专用代理：虚拟定位开启时直接应答伪造 Location /
        // 接管监听回调；未开启时退化为 PackageRewriteHandler（归属改写 +
        // Blockade 兜底），行为与之前一致。
        if ("location".equals(name)) {
            return new LocationSimHandler(name, origin);
        }
        // 归属类校验服务：参数自报包名须改宿主。package/activity 系列保持精确
        // 拦截（AmHook/PMS 代理），避免误伤 getPackageInfo(target) 等查询参数。
        // content 服务的 notifyChange 服务端按 authority 校验 provider exported，
        // 跨 uid 必抛，降级吞掉即可。
        if ("notification".equals(name) || "appops".equals(name)
                || "telephony.registry".equals(name) || "locale".equals(name)
                || "content".equals(name) || "clipboard".equals(name)
                || "phone".equals(name) || "user".equals(name)
                // shortcut 不在这里：ShortcutInfo 自带目标包名，服务端按
                // "包名==调用方"校验必抛；改包名只会存下一条指向不存在
                // Activity 的快捷方式（点了 ActivityNotFound）。Pulse jv0
                // 的做法是整体返回空表/false，等价于走 Blockade 兜底。
                || "appwidget".equals(name)
                // IME/Autofill 归属改写（EditorInfo/包名参数）。
                || "input_method".equals(name) || "autofill".equals(name)
                // AlarmManager 归属改写——IAlarmManager.set/setExact/
                // setRepeating/setWindow 首参 packageName 过服务端"包名+uid"
                // 校验，目标包名挂宿主 uid 直接 SecurityException
                // （推送 SDK 调 AlarmManager.set 被拒后主进程可能被杀）。
                || "alarm".equals(name)
                // 媒体会话归属改写（createSession 等首参包名）。
                || "media_session".equals(name)
                // 其余带归属校验的基础服务（Pulse 逐模块覆盖的那批）：参数里的
                // 包名/AttributionSource 一律改宿主。
                || "display".equals(name) || "bluetooth_manager".equals(name)
                || "nfc".equals(name) || "audio".equals(name)
                || "connectivity".equals(name) || "device_policy".equals(name)
                || "wallpaper".equals(name)
                || "uimode".equals(name) || "statusbar".equals(name)
                || "vibrator_manager".equals(name) || "hardware_properties".equals(name)
                || "companiondevice".equals(name) || "device_identifiers".equals(name)
                || "storagestats".equals(name) || "auth".equals(name)
                // domain_verification 不在这里：getDomainVerificationUserState
                // 的答复是"该包名下有哪些已声明域名"。改包名后拿到的是宿主
                // 的空表，调用方（Aurora 的 isDomainVerified 用 filterKeys 后
                // 直接 values.first()）立刻崩。改在 BlockadeHandler 里整体
                // 回 null，等价于"该包没有域名验证状态"。
                || "vpn_management".equals(name)) {
            return new PackageRewriteHandler(name, origin);
        }
        // permission_checker / permissionmgr / legacy_permission 故意不在此列：
        // 它们按"包名+uid"核对授权表，改写包名只会查到宿主的授权（多为未授予）。
        // 保持原参数让它按服务端规则抛 SecurityException，再由 Blockade 返回类型
        // 默认值（int=0 即 PERMISSION_GRANTED）——与 Pulse z51 直接应答 granted
        // 的效果一致。
        return new BlockadeHandler(name, origin);
    }

    /** 参数包名/AttributionSource 改写 + Blockade 兜底；SecurityException 按返回类型降级。 */
    static class PackageRewriteHandler extends BlockadeHandler {
        PackageRewriteHandler(String service, Object origin) {
            super(service, origin);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            try {
                PackageArgs.rewrite(args);
                return method.invoke(mOrigin, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                if (cause instanceof SecurityException) {
                    // 降级保留（抛异常会让目标在绑定失败场景直接崩），但必须
                    // 留下可诊断的 warn：方法名 + 原因，便于定位是哪次改写没
                    // 命中导致的归属校验失败。
                    Log.w("MiniMundo", mService + "." + method.getName()
                            + " security degrade: " + cause.getMessage());
                    Object fallback = Blockade.fallback(method, cause);
                    if (fallback != null) {
                        return fallback;
                    }
                    Class<?> rt = method.getReturnType();
                    if (rt == void.class) {
                        return null;
                    }
                    if (rt == boolean.class) {
                        return Boolean.FALSE;
                    }
                    if (rt == int.class) {
                        return 0;
                    }
                    if (rt == long.class) {
                        return 0L;
                    }
                    Log.w("MiniMundo", mService + "." + method.getName()
                            + " blocked, degraded: " + cause.getMessage());
                    return null;
                }
                return super.invoke(proxy, method, args);
            }
        }
    }

    /**
     * 定位服务专用代理。
     *
     * <p>虚拟定位开启时：</p>
     * <ul>
     *   <li>{@code getLastLocation} 直接返回伪造 Location，不穿透系统；</li>
     *   <li>{@code registerLocationListener}/{@code requestLocationUpdates} 由
     *       {@link LocSim} 自己向目标回调推伪造位置，<b>不向系统注册真实监听</b>
     *       ——否则真实坐标会盖掉伪造值（duola 引擎同款处置）；</li>
     *   <li>{@code getCurrentLocation} 单次延迟回调；</li>
     *   <li>{@code unregisterLocationListener}/{@code removeUpdates} 停止投递后
     *       照常穿透，清理可能存在的真实注册。</li>
     * </ul>
     *
     * <p>未开启时退化为 {@link PackageRewriteHandler}：参数包名改宿主 +
     * SecurityException 降级，与接入虚拟定位前的行为完全一致。</p>
     */
    static class LocationSimHandler extends PackageRewriteHandler {
        LocationSimHandler(String service, Object origin) {
            super(service, origin);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (LocSim.active()) {
                String n = method.getName();
                if ("getLastLocation".equals(n)) {
                    android.location.Location fake = LocSim.location();
                    if (fake != null) {
                        Log.i("MiniMundo", "loc sim getLastLocation -> fake");
                        return fake;
                    }
                } else if ("registerLocationListener".equals(n)
                        || "requestLocationUpdates".equals(n)) {
                    if (LocSim.register(args)) {
                        // registerLocationListener(A12+) 返回 boolean，
                        // 老版 requestLocationUpdates 返回 void。
                        return method.getReturnType() == boolean.class
                                ? Boolean.TRUE : null;
                    }
                } else if ("getCurrentLocation".equals(n)) {
                    if (LocSim.oneShot(args)) {
                        return null;
                    }
                } else if ("unregisterLocationListener".equals(n)
                        || "removeUpdates".equals(n)) {
                    // 停止本类投递后穿透：若此前存在真实注册也一并清掉。
                    LocSim.unregister(args);
                }
            }
            return super.invoke(proxy, method, args);
        }
    }

    /**
     * 外部存储卷改写——getVolumeList 返回的主卷 path 改指沙箱根。
     * A14 链条：Environment.getExternalStorageDirectory → UserEnvironment
     * .getExternalDirs → StorageManager.getVolumeList binder → VolumeInfo
     * .path。root 一改，Environment.buildXXX 系列拼出的所有外部路径（含
     * app 直接 root+"/Android/..." 硬编码拼法）都落沙箱。VolumeInfo/
     * ParceledListSlice 是 hidden 类，全程反射操作。
     */
    static class StorageVolumeHandler extends BlockadeHandler {
        StorageVolumeHandler(String service, Object origin) {
            super(service, origin);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            // mkdirs(String callingPkg, String path)：ContextImpl 建私有外部
            // 目录时的唯一一处 binder 校验。目标代码通过原始 ContextImpl
            // （makeApplication 现造的 appContext、目标自建 Context）调
            // getExternalFilesDir() 时，路径按目标包名拼出，服务端按
            // callingPkg(宿主) 校验 "does not contain calling package" 直接
            // SecurityException，ContextImpl 记 "Failed to ensure" 后返回
            // null（armultra.studio CloudApp.attachBaseContext 的 NPE 即由
            // 此而来）。Java 侧文件 IO 已由 IoRedirect 统一改写到沙箱，
            // 这里把被拒的 mkdirs 就地落到沙箱：新建的目录与后续
            // exists/write 看到的是同一份。
            if ("mkdirs".equals(method.getName()) && args != null) {
                try {
                    return super.invoke(proxy, method, args);
                } catch (SecurityException e) {
                    String path = firstAbsolutePath(args);
                    if (path == null || !com.minimundo.next.core.IoRedirect.isInstalled()) {
                        throw e;
                    }
                    boolean created = false;
                    try {
                        created = new java.io.File(path).mkdirs();
                    } catch (Throwable ignored) {
                    }
                    Log.i("MiniMundo", "mount.mkdirs sandbox fallback: " + path
                            + " (created=" + created + ")");
                    return null;
                }
            }
            // getVolumeList(int uid, String packageName, int flags) 的
            // packageName 参数必须改宿主——目标包名挂宿主 uid 过不了服务端
            // checkPackage，SecurityException 后 Blockade 返回空卷数组，
            // Environment.getExternalStorageDirectory 访问 storageVolumes[0]
            // 直接 ArrayIndexOutOfBoundsException（目标在 <clinit> 中访问
            // storageVolumes[0] 时会全线崩）。改宿主后返回宿主真实卷列表（主卷内容与包名
            // 无关），主卷 path 再由 rewriteMainVolume 指到沙箱根。
            PackageArgs.rewrite(args);
            Object result = super.invoke(proxy, method, args);
            if ("getVolumeList".equals(method.getName()) && result != null) {
                rewriteMainVolume(result);
            }
            return result;
        }

        /** mkdirs 参数里的绝对路径（callingPkg 是普通包名，不会以 / 开头）。 */
        private static String firstAbsolutePath(Object[] args) {
            for (Object a : args) {
                if (a instanceof String && ((String) a).startsWith("/")) {
                    return (String) a;
                }
            }
            return null;
        }

        private static void rewriteMainVolume(Object slice) {
            try {
                Object list = com.minimundo.next.clone.Reflect.invokeNoArg(slice, "getList");
                if (!(list instanceof java.util.List)) {
                    return;
                }
                android.content.Context host = com.minimundo.next.core.Engine.context();
                if (host == null) {
                    return;
                }
                // 主卷 path 指 <scopedStorage>/<目标包>（app 视角外部根）。
                File sandbox = com.minimundo.next.clone.StorageEnv.externalRoot(host);
                for (Object vi : (java.util.List<?>) list) {
                    Object path = com.minimundo.next.clone.Reflect.get(vi, "path");
                    if (path instanceof String && ((String) path).startsWith("/storage/emulated/0")) {
                        com.minimundo.next.clone.Reflect.set(vi, "path", sandbox.getAbsolutePath());
                        Log.i("MiniMundo", "storage volume main redirected to "
                                + sandbox.getAbsolutePath());
                        break;
                    }
                }
            } catch (Throwable t) {
                Log.w("MiniMundo", "volume rewrite failed", t);
            }
        }
    }

    /** 透传 + Blockade 兜底（Mundo blockade 挂点）。可继承扩展拦截逻辑。 */
    static class BlockadeHandler implements InvocationHandler {

        final String mService;
        final Object mOrigin;

        BlockadeHandler(String service, Object origin) {
            mService = service;
            mOrigin = origin;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            long started = Perf.mark();
            try {
                // 域名验证状态是"这个包声明了哪些 autoVerify 域名"的清单。
                // 克隆进程里无论查目标包名（跨 uid 被拒）还是改查宿主（拿到
                // 宿主的空表），答出来的都不是调用方要的那份清单，而 Aurora
                // 的 isDomainVerified 是 filterKeys 后直接 values.first()，
                // 空表当场 NoSuchElementException。回 null 表示"没有验证
                // 状态"——这正是未声明 autoVerify 应用的正常答复（AOSP 的
                // DomainVerificationService 在 pkgState 缺失时也返回 null）。
                if ("domain_verification".equals(mService)) {
                    String n0 = method.getName();
                    if (("getDomainVerificationUserState".equals(n0)
                            || "getDomainVerificationInfo".equals(n0))
                            && asksForTarget(args)) {
                        Log.i("MiniMundo", "dv." + n0 + " -> null");
                        return null;
                    }
                }
                Object result = method.invoke(mOrigin, args);
                // IPackageInstaller 是 getPackageInstaller 的返回值，binder
                // 一出服务端就脱离本代理，里面的 getMySessions/createSession
                // 全部按"包名属于调用 uid"校验，克隆目标必被拒（Aurora Store
                // 的 AuroraApp.onCreate 因此抛 "Package com.aurora.store
                // does not belong to 18812" 让 Application 创建失败，连锁
                // Hilt 崩溃）。在这里就地包一层改写+降级。
                if (result != null && "package".equals(mService)
                        && "getPackageInstaller".equals(method.getName())) {
                    return CompatFlags.installerHook()
                            ? PackageInstallerGuard.wrap(result) : result;
                }
                traceEmpty(mService, method.getName(), args, result);
                return result;
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                Object fallback = Blockade.fallback(method, cause);
                if (fallback != null) {
                    return fallback;
                }
                if (cause instanceof SecurityException && "package".equals(mService)) {
                    // PMS 的"包是否属于调用 uid"校验：目标包名 + 宿主 uid
                    // 必被拒，而这批调用拿不到值时目标常在 UI 帧里抛穿
                    // （Aurora 的 canRequestPackageInstalls 直接把 Compose
                    // composition 打崩）。用宿主身份重试一次，语义上等价于
                    // "这个分身是否具备该能力"。
                    String n = method.getName();
                    if (isOwnershipRejection(cause) && args != null && args.length > 0) {
                        PackageArgs.rewrite(args);
                        try {
                            Object retried = method.invoke(mOrigin, args);
                            Log.i("MiniMundo", "pm." + n + " retried as host");
                            return retried;
                        } catch (java.lang.reflect.InvocationTargetException retry) {
                            cause = retry.getCause() != null ? retry.getCause() : retry;
                            fallback = Blockade.fallback(method, cause);
                            if (fallback != null) {
                                return fallback;
                            }
                            throw cause;
                        }
                    }
                    // 组件启停改的是真实安装包状态（会影响未克隆的原应用），
                    // 克隆内本就该拒绝；吞掉让调用方（WorkManager 的
                    // WM-PackageManagerHelper 等）按成功继续。
                    if ("setComponentEnabledSetting".equals(n)
                            || "setApplicationEnabledSetting".equals(n)) {
                        Log.v("MiniMundo", "pm." + n + " swallowed: " + cause.getMessage());
                        return null;
                    }
                }
                throw cause;
            } finally {
                Perf.slow(mService, method.getName(), started);
            }
        }

        /**
         * 判定 SecurityException 是否属于"包不属于调用 uid"这一类。
         * 命中后用宿主身份重试（见调用点），其余 SecurityException 保持原样抛出。
         */
        private static boolean isOwnershipRejection(Throwable cause) {
            String m = cause.getMessage();
            return m != null && (m.contains("does not own package")
                    || m.contains("does not belong to")
                    || m.contains("does not match caller"));
        }

        /**
         * 首个字符串参数是不是当前克隆目标。只对目标包的域名验证查询作答，
         * 其余包（宿主自己要查的）继续走真实服务。
         */
        private static boolean asksForTarget(Object[] args) {
            if (args == null) {
                return false;
            }
            String target = com.minimundo.next.clone.CloneConfig.target();
            for (Object a : args) {
                if (a instanceof String) {
                    return a.equals(target);
                }
            }
            return false;
        }

        /**
         * 空集合/空数组取证（见 {@link BinderTrace}）：只关心主线程上的空结果，
         * 非集合返回值一律跳过，热路径开销是一次 instanceof。
         */
        private static void traceEmpty(String service, String name, Object[] args, Object result) {
            if (result == null) {
                return;
            }
            int n;
            if (result instanceof java.util.Collection) {
                n = ((java.util.Collection<?>) result).size();
            } else if (result instanceof java.util.Map) {
                n = ((java.util.Map<?, ?>) result).size();
            } else if (result.getClass().isArray()) {
                n = java.lang.reflect.Array.getLength(result);
            } else {
                return;
            }
            if (n == 0) {
                BinderTrace.empty(service, name, args);
            }
        }
    }
}
