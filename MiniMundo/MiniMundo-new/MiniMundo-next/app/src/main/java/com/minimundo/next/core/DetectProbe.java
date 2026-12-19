package com.minimundo.next.core;

import android.util.Log;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 检测点探针：记录目标调用"多开/沙箱自检"类系统 API 的现场。
 *
 * <p>克隆被目标识别时，日志里只有目标自己的混淆栈，看不出它到底问了哪个问题。
 * 这里在 IPackageManager/IActivityManager 代理入口对一组高危方法做限频采样，
 * 每条记下方法、参数与<b>目标侧的调用方类</b>（栈上第一个非本引擎帧）——
 * 拿到一次 logcat 就能定位判定入口，不必再猜。</p>
 *
 * <p>限频：每个方法最多 3 条，总量上限 {@link #MAX} 条，命中后直接返回，
 * 高频路径的开销只有一次 map 查询。</p>
 */
public final class DetectProbe {

    private static final String TAG = "MMProbe";

    /** 总条数上限。 */
    private static final int MAX = 80;

    /** 单个方法最多记录的条数。 */
    private static final int PER_METHOD = 3;

    /** 栈扫描深度。 */
    private static final int STACK_FRAMES = 24;

    private static final java.util.Map<String, Integer> SEEN = new ConcurrentHashMap<>();

    private static final AtomicInteger TOTAL = new AtomicInteger();

    private static final AtomicInteger PATH_SEEN = new AtomicInteger();

    private static final AtomicInteger IDENTITY_SEEN = new AtomicInteger();

    /** 高危方法名（前缀匹配的见 {@link #prefixInteresting}）。 */
    private static final java.util.Set<String> INTERESTING =
            new java.util.HashSet<>(java.util.Arrays.asList(
                    "getPackagesForUid", "getNameForUid", "getNamesForUid",
                    "getPackageUid", "getPackageUidAsUser", "getPackageGids",
                    "getPackagesHoldingPermissions", "getSharedLibraries",
                    "getRunningAppProcesses", "getRunningServices", "getRunningTasks",
                    "getRecentTasks", "getMyMemoryState", "getInstallerPackageName",
                    "checkSignatures", "getPackagesForUidAndFlags",
                    "getPackageArchiveInfo", "getInstallSourceInfo",
                    "getInstallSourceInfoAsUser", "resolveContentProvider",
                    "getProviderInfo", "getPackageGids"));

    /** 前缀匹配：安装列表一族（含 AsUser 变体）。 */
    private static final String[] PREFIXES = {
            "getInstalledPackages", "getInstalledApplications", "getInstalledModules"};

    private DetectProbe() {
    }

    /** 代理入口调用；非克隆进程或未命中名单时开销为一次 set 查询。 */
    public static void observe(String service, String method, Object[] args) {
        try {
            if (method == null || !com.minimundo.next.clone.CloneConfig.enabled()) {
                return;
            }
            if (!isInteresting(service, method, args)) {
                return;
            }
            if (TOTAL.get() >= MAX) {
                return;
            }
            String key = service + "." + method;
            Integer n = SEEN.get(key);
            if (n != null && n >= PER_METHOD) {
                return;
            }
            if (n == null && SEEN.size() >= MAX) {
                return;
            }
            SEEN.put(key, n == null ? 1 : n + 1);
            TOTAL.incrementAndGet();
            Log.i(TAG, "probe " + key + hint(args) + " <- " + caller());
        } catch (Throwable ignored) {
        }
    }

    private static boolean isInteresting(String service, String method, Object[] args) {
        if ("package".equals(service)) {
            if (INTERESTING.contains(method)) {
                return true;
            }
            // 按包名点查宿主（com.minimundo.next）是典型的克隆探测；查自己
            // 包名是正常业务，不记。
            // 带签名位查任何包都要记：签名/证书是"版本不安全"这类判定的头号来源。
            if (("getPackageInfo".equals(method) || "getPackageInfoAsUser".equals(method))
                    && hasSignatureFlag(args)) {
                return true;
            }
            if ("getPackageInfo".equals(method) || "getApplicationInfo".equals(method)
                    || "getPackageInfoAsUser".equals(method)
                    || "getApplicationInfoAsUser".equals(method)) {
                return args != null && args.length > 0 && args[0] instanceof String
                        && isHostPackage((String) args[0]);
            }
            for (String p : PREFIXES) {
                if (method.startsWith(p)) {
                    return true;
                }
            }
            return false;
        }
        if ("activity".equals(service) || "activity_task".equals(service)) {
            return INTERESTING.contains(method);
        }
        return false;
    }

    /** 是否需要抓返回值：只对带签名位的包信息查询返回 true。 */
    public static boolean isSignatureQuery(String method, Object[] args) {
        if (method == null) {
            return false;
        }
        if (!method.startsWith("getPackageInfo") && !method.startsWith("getApplicationInfo")) {
            return false;
        }
        return hasSignatureFlag(args);
    }

    /** flags 参数里是否带 GET_SIGNATURES / GET_SIGNING_CERTIFICATES。 */
    private static boolean hasSignatureFlag(Object[] args) {
        if (args == null) {
            return false;
        }
        for (Object a : args) {
            long v = -1;
            if (a instanceof Integer) {
                v = (Integer) a;
            } else if (a instanceof Long) {
                v = (Long) a;
            }
            if (v < 0) {
                continue;
            }
            if ((v & 0x40L) != 0 || (v & 0x08000000L) != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 包信息查询返回后调用：带签名位时把证书摘要打出来。
     *
     * <p>"版本不安全"最省事的实现就是比对自家签名；克隆里若 PM 按 uid 解析，
     * 返回的可能是宿主证书，摘要与官方不一致即被判死。这里把摘要直接落到日志，
     * 与宿主 apk 的证书摘要一比对就能确认。</p>
     */
    public static void packageResult(String method, Object[] args, Object result) {
        try {
            if (!com.minimundo.next.clone.CloneConfig.enabled()) {
                return;
            }
            if (!hasSignatureFlag(args) || !(result instanceof android.content.pm.PackageInfo)) {
                return;
            }
            if (TOTAL.get() >= MAX + 20) {
                return;
            }
            android.content.pm.PackageInfo pi = (android.content.pm.PackageInfo) result;
            StringBuilder sb = new StringBuilder();
            sb.append("sig ").append(method).append('(').append(pi.packageName).append(')');
            if (pi.signatures != null && pi.signatures.length > 0) {
                for (android.content.pm.Signature sig : pi.signatures) {
                    sb.append(" sha256=").append(digest(sig.toByteArray()));
                }
            } else {
                sb.append(" signatures=null");
            }
            if (pi.signingInfo != null) {
                sb.append(" signingInfo=true");
            }
            sb.append(" <- ").append(caller());
            TOTAL.incrementAndGet();
            Log.i(TAG, sb.toString());
        } catch (Throwable ignored) {
        }
    }

    /** 文件访问探针：只看 apk 与 /data/app 路径，限量。 */
    public static void path(String op, String raw) {
        try {
            if (raw == null || PATH_SEEN.get() >= 40) {
                return;
            }
            if (!raw.contains(".apk") && !raw.contains("/data/app/")) {
                return;
            }
            PATH_SEEN.incrementAndGet();
            Log.i(TAG, "path " + op + " " + raw + " <- " + caller());
        } catch (Throwable ignored) {
        }
    }

    private static String digest(byte[] data) {
        try {
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] out = md.digest(data);
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 参数是否为宿主包名。 */
    private static boolean isHostPackage(String pkg) {
        try {
            android.content.Context host = Engine.context();
            if (host != null && pkg.equals(host.getPackageName())) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return "com.minimundo.next".equals(pkg);
    }

    /** 参数摘要：字符串截断，整数原样，最多 4 个。 */
    private static String hint(Object[] args) {
        if (args == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (Object a : args) {
            if (shown >= 4) {
                break;
            }
            if (a instanceof String) {
                String s = (String) a;
                if (s.length() > 48) {
                    s = s.substring(0, 48) + "...";
                }
                sb.append('(').append(s).append(')');
            } else if (a instanceof Integer || a instanceof Long || a instanceof Boolean) {
                sb.append('(').append(a).append(')');
            } else if (a != null) {
                sb.append('(').append(a.getClass().getSimpleName()).append(')');
            } else {
                sb.append("(null)");
            }
            shown++;
        }
        return sb.toString();
    }

    /** 身份类查询的返回值取证：uid / 包列表 / 安装来源。 */
    public static void identity(String method, Object[] args, Object result) {
        try {
            if (!com.minimundo.next.clone.CloneConfig.enabled()) {
                return;
            }
            if (IDENTITY_SEEN.get() >= 24) {
                return;
            }
            String value;
            if (result instanceof String[]) {
                value = java.util.Arrays.toString((String[]) result);
            } else {
                value = String.valueOf(result);
            }
            if (value.length() > 80) {
                value = value.substring(0, 80) + "...";
            }
            IDENTITY_SEEN.incrementAndGet();
            Log.i(TAG, "id " + method + hint(args) + " = " + value + " <- " + caller());
        } catch (Throwable ignored) {
        }
    }

    /** 栈上第一个不属于本引擎的帧——即目标侧发起检测的位置。 */
    private static String caller() {
        try {
            StackTraceElement[] stack = Thread.currentThread().getStackTrace();
            int frames = Math.min(stack.length, STACK_FRAMES);
            for (int i = 2; i < frames; i++) {
                String cls = stack[i].getClassName();
                if (cls == null) {
                    continue;
                }
                if (cls.startsWith("com.minimundo.next.") || cls.startsWith("com.minimundo.")) {
                    continue;
                }
                if (cls.startsWith("java.") || cls.startsWith("android.")
                        || cls.startsWith("libcore.") || cls.startsWith("com.android.")) {
                    continue;
                }
                return cls + "." + stack[i].getMethodName() + ":" + stack[i].getLineNumber();
            }
            return "?";
        } catch (Throwable t) {
            return "?";
        }
    }
}
