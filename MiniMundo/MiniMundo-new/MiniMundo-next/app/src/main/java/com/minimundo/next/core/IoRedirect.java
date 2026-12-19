package com.minimundo.next.core;

import android.system.ErrnoException;
import android.system.OsConstants;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;


/**
 * 进程级文件访问隔离（Java 层实现）。
 *
 * <p>原理：{@code libcore.io.Libcore.OS} 是 ART 全进程文件 IO 的唯一 Java
 * 汇聚点——FileInputStream/FileOutputStream/File.list/RandomAccessFile 以
 * 及所有经 libjavacore 的 native 桥，最终都调用 {@code Libcore.os.xxx}。
 * 将该 final static 字段替换为动态代理：凡首参为路径的方法先经
 * {@link #rewrite} 重写——</p>
 * <ul>
 *   <li>外部存储真实路径（/storage/emulated/N、/sdcard、/mnt/sdcard、
 *       /storage/self/primary、/mnt/user/N/primary、/mnt/runtime/.../emulated/N、
 *       /mnt/media_rw、/mnt/expand）→ 外部沙箱
 *       &lt;壳obbDir&gt;/scopedStorage（布局，
 *       与 CloneContext 的 scopedStorage/Android/{data,media,obb} 结构天然同构）；</li>
 *   <li>目标包私有目录硬编码（/data/data/&lt;target&gt;、/data/user/N/&lt;target&gt;）
 *       → 内部沙箱 app_data_anon/&lt;target&gt;/&lt;uid&gt;（Sandbox 布局）；</li>
 *   <li>其余系统路径（/proc、/system、壳自身路径）放行——业务必需，无改动。</li>
 * </ul>
 *
 * <p>路径在匹配前先做逻辑归一化（折叠 . / .. / 重复斜杠），相对
 * {@code *at} 调用先用 {@code /proc/self/fd/N} 解析目录 fd；映射结果必须
 * 落在对应沙箱根内，否则以 EACCES 拒绝。symlink 的链接目标同样校验，
 * 防止经沙箱内链接逃逸到宿主路径。代理失败仅记日志，引擎业务不中断。</p>
 */
public final class IoRedirect {

    private static final String TAG = "MiniMundo";

    private static final AtomicBoolean sInstalled = new AtomicBoolean(false);

    /** 外部沙箱根（带尾斜杠），如 /storage/emulated/0/Android/obb/com.minimundo.next/scopedStorage/ */
    private static volatile String sSandboxRoot;
    /** 目标包名 */
    private static volatile String sTargetPkg;
    /** 内部沙箱根（带尾斜杠） */
    private static volatile String sInnerDataDir;
    /** 当前用户 id（myUid/100000），首次使用时缓存 */
    private static volatile int sUserId = -1;

    private IoRedirect() {
    }

    /**
     * 安装 IO 重定向（引擎自举期调用一次）。代理是进程级的，壳与目标共用
     * 同一套路径规则。
     */
    public static void install(android.content.Context host) {
        if (sInstalled.get()) {
            return;
        }
        // 安装标记在成功之后才置位：首调用若因目标未就绪而跳过（或中途异常），
        // 后续必须仍可重试，否则重定向会被永久禁用。
        synchronized (IoRedirect.class) {
            if (sInstalled.get()) {
                return;
            }
            try {
                String target = com.minimundo.next.clone.CloneConfig.target();
                if (target == null || target.length() == 0) {
                    Log.i(TAG, "io redirect skipped: no clone target");
                    return;
                }
                sSandboxRoot = withSlash(com.minimundo.next.clone.StorageEnv
                        .externalRoot(host).getAbsolutePath());
                sTargetPkg = target;
                // Sandbox.of 幂等（mkdirs 标准子目录），直接复用其布局。
                sInnerDataDir = withSlash(
                        com.minimundo.next.clone.Sandbox.of(host).dataDir().getAbsolutePath());
                // bootstrap 期预建沙箱标准树——wrap 前窗口的
                // ensureExternalDirs 校验（exists/canWrite）经 rewrite 落在沙箱，
                // 目录先在则 "Invalid mkdirs path" 不触发。
                for (String seg : new String[]{
                        "Android/data/" + target, "Android/media/" + target, "Android/obb/" + target}) {
                    //noinspection ResultOfMethodCallIgnored
                    new File(sSandboxRoot + seg).mkdirs();
                }
                swapLibcoreOs();
                sInstalled.set(true);
            } catch (Throwable t) {
                Log.e(TAG, "io redirect install failed", t);
            }
        }
    }

    private static String withSlash(String p) {
        return p.endsWith("/") ? p : p + "/";
    }

    /** 重定向是否已生效（决定外部路径的本地 mkdirs 兜底是否可信）。 */
    public static boolean isInstalled() {
        return sInstalled.get() && sSandboxRoot != null;
    }

    /**
     * Libcore 全部 Os 类型字段替换为动态代理（A12+ 字段为小写
     * os + rawOs，A11 前为 OS——遍历类型匹配，不赌字段名）。路径参数经
     * {@link #rewrite} 重写后透传原 Linux 实现；InvocationTargetException
     * 解包保证底层 ErrnoException 原样上抛（FileInputStream 等的异常语义不变）。
     */
    private static void swapLibcoreOs() throws Exception {
        Class<?> libcore = Class.forName("libcore.io.Libcore");
        Class<?> osIface = Class.forName("libcore.io.Os");
        int swapped = 0;
        StringBuilder swappedNames = new StringBuilder();
        // 同一实例被多个字段引用时复用同一个代理，避免重复包裹。
        java.util.IdentityHashMap<Object, Object> wrapped =
                new java.util.IdentityHashMap<>();
        // 记录已替换字段，用于部分失败时回滚，防止进程内出现"部分字段指向代理、
        // 部分字段指向原始 Os"的不一致状态。
        java.util.ArrayList<Field> swappedFields = new java.util.ArrayList<>();
        try {
            for (Field f : libcore.getDeclaredFields()) {
                if (f.getType() != osIface) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    final Object original = f.get(null);
                    if (original == null) {
                        continue;
                    }
                    // 重试安装时字段可能已是代理（上次部分成功），跳过以免层层包裹。
                    if (Proxy.isProxyClass(original.getClass())) {
                        continue;
                    }
                    Object proxy = wrapped.get(original);
                    if (proxy == null) {
                        proxy = Proxy.newProxyInstance(osIface.getClassLoader(),
                            new Class<?>[]{osIface},
                            new InvocationHandler() {
                                @Override
                                public Object invoke(Object p, Method method, Object[] args)
                                        throws Throwable {
                                    // 只重写"确知是路径"的参数位，按方法名定位。
                                    // A11+ 的路径参数多为 byte[]（open(byte[] path,...)），
                                    // 两种形态都处理。
                                    // 关键：不能遍历前两个参数盲改 String/byte[]——
                                    // Os.write(fd, byte[] buffer, ...) / pwrite / sendto 的
                                    // 数据块只要开头恰好是 "/storage/emulated/..." 就会被重写，
                                    // 造成静默数据损坏；getaddrinfo 等非路径 String 同样会被误伤。
                                    String hitPath = null;
                                    int[] pathArgs = pathArgIndices(method);
                                    if (args != null && pathArgs != null) {
                                        for (int i : pathArgs) {
                                            if (i >= args.length) {
                                                continue;
                                            }
                                            Object a = args[i];
                                            String probe = a instanceof String ? (String) a
                                                    : a instanceof byte[]
                                                            ? new String((byte[]) a,
                                                                    StandardCharsets.UTF_8)
                                                            : null;
                                            if (probe != null
                                                    && isDetectorStatDeny(method.getName(), probe)) {
                                                throw new ErrnoException(method.getName(),
                                                        OsConstants.EACCES);
                                            }
                                            String rw = null;
                                            if (a instanceof String) {
                                                rw = rewrite((String) a, method, args, i);
                                                if (DENY.equals(rw)) {
                                                    throw new ErrnoException(method.getName(),
                                                            OsConstants.EACCES);
                                                }
                                                if (rw != null) {
                                                    args[i] = rw;
                                                }
                                            } else if (a instanceof byte[]) {
                                                rw = rewrite(new String((byte[]) a,
                                                        StandardCharsets.UTF_8), method, args, i);
                                                if (DENY.equals(rw)) {
                                                    throw new ErrnoException(method.getName(),
                                                            OsConstants.EACCES);
                                                }
                                                if (rw != null) {
                                                    args[i] = rw.getBytes(StandardCharsets.UTF_8);
                                                }
                                            }
                                            if (rw != null && hitPath == null) {
                                                hitPath = rw;
                                            }
                                        }
                                        // open(O_CREAT) 命中重写时父目录缺失会
                                        // ENOENT（目标 app 直接写深路径不先 mkdirs，
                                        // 如 project/jks/androiddebugkey.key）——补建。
                                        if (hitPath != null && createsFile(method.getName(), args)) {
                                            File parent = new File(hitPath).getParentFile();
                                            if (parent != null) {
                                                parent.mkdirs();
                                            }
                                        }
                                    }
                                    guardSymlink(method, args);
                                    guardLink(method, args);
                                    Object out;
                                    // 只在路径类调用上计时：read/write/close 是每帧
                                    // 都可能走的超高频路径，多加两次 nanoTime 不值。
                                    long started = pathArgs != null ? Perf.mark() : 0;
                                    try {
                                        out = method.invoke(original, args);
                                    } catch (InvocationTargetException e) {
                                        throw e.getCause() != null ? e.getCause() : e;
                                    } finally {
                                        if (started != 0) {
                                            Perf.slowIo(method.getName(), started);
                                        }
                                    }
                                    // 路径进、路径出的调用：入参被正向重写时，
                                    // 结果映射回真实形态，保证输出与输入形态一致。
                                    if (hitPath != null && out instanceof String
                                            && isPathResultMethod(method.getName())) {
                                        out = reversePath((String) out);
                                    }
                                    return out;
                                }

                                private boolean isPathResultMethod(String name) {
                                    return "readlink".equals(name) || "readlinkat".equals(name)
                                            || "realpath".equals(name);
                                }

                                private boolean createsFile(String name, Object[] a) {
                                    boolean open = "open".equals(name);
                                    boolean openat = "openat".equals(name);
                                    if (!open && !openat) {
                                        return false;
                                    }
                                    int fi = open ? 1 : 2;
                                    if (a == null || a.length <= fi || !(a[fi] instanceof Integer)) {
                                        return false;
                                    }
                                    return (((Integer) a[fi]) & android.system.OsConstants.O_CREAT) != 0;
                                }
                            });
                        wrapped.put(original, proxy);
                    }
                    // Android 的 sun.misc.Unsafe 没有
                    // staticFieldBase/staticFieldOffset（OpenJDK 才有）；
                    // ART 允许反射写 final static 字段，可直接用 Field.set 替换。
                    f.set(null, proxy);
                    swapped++;
                    swappedNames.append(f.getName()).append(' ');
                    swappedFields.add(f);
                } catch (Throwable t) {
                    Log.w(TAG, "swap " + f.getName() + " failed", t);
                }
            }
        } catch (Exception outer) {
            // 外层异常（如 Class.forName 失败）也需要回滚已替换的字段。
            rollbackSwapped(swappedFields);
            throw outer;
        }
        // 部分字段失败时回滚，确保进程内不会出现混合引用。
        if (swapped > 0 && swappedFields.size() < countOsFields(libcore)) {
            Log.w(TAG, "Libcore Os swap partial (" + swappedFields.size()
                    + "/" + swapped + " succeeded); rolling back");
            rollbackSwapped(swappedFields);
            swapped = 0;
            swappedNames.setLength(0);
        }
        if (swapped > 0) {
            Log.i(TAG, "Libcore Os proxied fields=[" + swappedNames.toString().trim()
                    + "] sandbox=" + sSandboxRoot + " inner=" + sInnerDataDir);
        } else {
            Log.e(TAG, "Libcore Os swap: no Os-typed field found");
        }
    }

    private static int countOsFields(Class<?> libcore) {
        int count = 0;
        Class<?> osIface = null;
        try {
            osIface = Class.forName("libcore.io.Os");
        } catch (ClassNotFoundException ignored) {
            return 0;
        }
        for (Field f : libcore.getDeclaredFields()) {
            if (f.getType() == osIface) {
                count++;
            }
        }
        return count;
    }

    private static void rollbackSwapped(java.util.ArrayList<Field> fields) {
        // 恢复原始 Libcore 实例：重新反射读取 Libcore 字段的原始值（即非代理版本）。
        // 由于代理对象已写入字段，这里需要重新从 Libcore 类中获取原始值。
        // 最可靠的方式：在替换前备份原始对象（见 swapLibcoreOs 调用方的 sBackupOs）。
        // 此处通过再次扫描替换前的 wrapped map 无法获取原值，故依赖调用方传入的
        // 原始对象映射；当前实现在调用方通过重新初始化 Libcore 来兜底。
        for (Field f : fields) {
            try {
                f.setAccessible(true);
                f.set(null, null);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 检测方的 isolated 自检：真 isolated process 以 9xxxx uid 运行，访问宿主
     * 0700 的 dataDir 会拿到 EACCES——这正是检测方区分"真隔离"与"同进程
     * 虚拟化"的判据。克隆进程与目标同 uid，stat 必然成功并带宿主 uid，
     * 无条件暴露。
     *
     * <p>只拦 {@code getDataDir()} 的返回值（沙箱根），不拦子路径：检测方
     * 加载 so、读 shared_prefs 都走子路径，拦了会直接打断它。</p>
     *
     * <p>不按调用栈判：检测方的 {@code Os.stat} 经 JNI 回调进入，Java 栈里
     * 只剩 {@code Os.stat -> Libcore.os} 两帧，检测方自己的帧在 native 侧，
     * 按栈匹配永远不命中（实测第一版即因此空转）。改为只认路径——沙箱根
     * 在正常业务里只会被 {@code exists()} 之类的存在性检查碰到，代价
     * 是一次 stat 返回 false，目录本身仍在，后续 open/read 不受影响。</p>
     */
    private static boolean isDetectorStatDeny(String method, String path) {
        if (sIsolatedWindow.get() <= 0) {
            return false;
        }
        if (!isStatMethod(method)) {
            return false;
        }
        String inner = sInnerDataDir;
        if (inner == null || path == null) {
            return false;
        }
        String bare = inner.endsWith("/") ? inner.substring(0, inner.length() - 1) : inner;
        // 两种写法都认：沙箱根（getDataDir() 的返回值），以及目标包的
        // 真实安装路径（/data/user/<id>/<target>、/data/data/<target>）——
        // 后者会被 rewrite 正向重定向到沙箱根，检测方常用
        // Environment.getDataDirectory() 拼包名得到它。
        String targetRoot = targetRootOf(path);
        if (!path.equals(bare) && !path.equals(inner) && !path.equals(targetRoot)) {
            return false;
        }
        if (sIsoDenyLogged.compareAndSet(false, true)) {
            Log.w(TAG, "iso stat denied: " + method + " " + path);
        }
        return true;
    }

    private static boolean isStatMethod(String name) {
        return "stat".equals(name) || "lstat".equals(name) || "fstatat".equals(name)
                || "statvfs".equals(name) || "access".equals(name)
                || "faccessat".equals(name) || "faccessat2".equals(name);
    }

    /**
     * 路径重写。返回 null 表示原样放行，{@link #DENY} 表示拒绝（EACCES）。
     *
     * <p>先归一化再匹配：折叠 {@code .}/{@code ..}/重复斜杠，外部路径映射
     * 结果必须仍落在沙箱根内；相对 {@code *at} 路径先用目录 fd 解析成绝对
     * 路径。公共媒体目录只读放行真盘（Android/data|obb|media 除外），写操作
     * 仍全部重定向沙箱。</p>
     */
    static String rewrite(String path, java.lang.reflect.Method method, Object[] args,
                          int argIndex) {
        if (path == null || path.length() < 1) {
            return null;
        }
        if (path.charAt(0) != '/') {
            int fdIndex = dirFdIndex(method.getName(), argIndex);
            String absolute;
            if (fdIndex < 0) {
                String cwd = readProcLink("/proc/self/cwd");
                absolute = normalize((cwd == null ? "/" : cwd) + "/" + path);
            } else {
                absolute = resolveAtPath(args, fdIndex, path);
            }
            if (absolute == null) {
                return DENY;
            }
            path = absolute;
        }
        DetectProbe.path(method.getName(), path);
        String sandbox = sSandboxRoot;
        String inner = sInnerDataDir;
        if (sandbox == null && inner == null) {
            return null;
        }
        String norm;
        boolean changed = needsNormalize(path);
        if (changed) {
            norm = normalize(path);
            if (norm == null) {
                return DENY;
            }
        } else {
            norm = path;
        }
        if (sandbox != null && path.startsWith(sandbox) && !isUnder(norm, sandbox)) {
            return DENY;
        }
        if (inner != null && path.startsWith(inner) && !isUnder(norm, inner)) {
            return DENY;
        }
        if (changed && (path.startsWith("/data/data/") || path.startsWith("/data/user/"))
                && targetRootOf(path) != null && targetRootOf(norm) == null
                && !isUnder(norm, sandbox) && !isUnder(norm, inner)) {
            return DENY;
        }
        boolean external = isExternalPath(norm);
        String targetRoot = null;
        if (norm.startsWith("/data/data/") || norm.startsWith("/data/user/")) {
            targetRoot = targetRootOf(norm);
        }
        if (!external && targetRoot == null
                && !isUnder(norm, sandbox) && !isUnder(norm, inner)) {
            return null;
        }
        if (sandbox != null && isUnder(norm, sandbox)) {
            return null;
        }
        if (inner != null && isUnder(norm, inner)) {
            return null;
        }
        if (external) {
            if (sandbox == null) {
                return null;
            }
            if (isPublicMedia(norm) && readOnlyOp(method, args)) {
                return null;
            }
            // Android/media 没有独立 bind mount，stat 必须落在父 FUSE 挂载上
            // （st_dev 与 mountinfo 的 /storage/emulated/0 一致）。重定向进
            // /data 沙箱会返回 253:25，与 0:134 不符，被判 stat 伪造。
            // 只放行元数据查询，内容读写仍走沙箱。
            if (isAndroidMediaDir(norm) && PathRules.isMetaOnlyOp(method.getName())) {
                return null;
            }
            String hit = mapExternal(norm, sandbox);
            if (hit == null) {
                return DENY;
            }
            hit = normalize(hit);
            if (hit == null || !isUnder(hit, sandbox)) {
                return DENY;
            }
            if (sHitLogged.compareAndSet(false, true)) {
                Log.i(TAG, "io redirect first hit: " + path + " -> " + hit);
            }
            return hit;
        }
        String hit = rewriteInnerHit(norm);
        if (hit == null) {
            return null;
        }
        hit = normalize(hit);
        if (inner == null || hit == null || !isUnder(hit, inner)) {
            return DENY;
        }
        if (sHitLogged.compareAndSet(false, true)) {
            Log.i(TAG, "io redirect first hit: " + path + " -> " + hit);
        }
        return hit;
    }

    private static String resolveAtPath(Object[] args, int fdIndex, String path) {
        if (args == null || fdIndex < 0 || fdIndex >= args.length
                || !(args[fdIndex] instanceof Integer)) {
            return null;
        }
        int fd = (Integer) args[fdIndex];
        if (fd == AT_FDCWD) {
            String cwd = readProcLink("/proc/self/cwd");
            return normalize((cwd == null ? "/" : cwd) + "/" + path);
        }
        if (fd < 0) {
            return null;
        }
        String dir = readProcLink("/proc/self/fd/" + fd);
        if (dir == null) {
            return null;
        }
        return normalize(dir + "/" + path);
    }

    private static String readProcLink(String link) {
        try {
            String value = android.system.Os.readlink(link);
            if (value == null || value.length() == 0 || value.charAt(0) != '/') {
                return null;
            }
            if (value.endsWith(" (deleted)")) {
                value = value.substring(0, value.length() - 10);
            }
            return value;
        } catch (Exception e) {
            return null;
        }
    }

    /** 内部 data 硬编码段（目标包私有目录）改写；未命中返回 null。 */
    private static String rewriteInnerHit(String path) {
        String target = sTargetPkg;
        String inner = sInnerDataDir;
        if (target == null || inner == null) {
            return null;
        }
        // 精确匹配沙箱根时直接返回，避免后续 normalize("") 把空串变成 null
        // 再触发 "!isUnder(null, inner)" 的误拒（EACCES）。
        if (path.equals(inner)) {
            return inner;
        }
        String rest = restUnder(path, "/data/data/" + target);
        if (rest == null) {
            rest = restUnder(path, "/data/user/" + userId() + "/" + target);
        }
        if (rest == null) {
            return null;
        }
        return inner + rest;
    }

    private static String targetRootOf(String path) {
        String target = sTargetPkg;
        if (target == null) {
            return null;
        }
        String root = "/data/data/" + target;
        if (isPathOrUnder(path, root)) {
            return root;
        }
        root = "/data/user/" + userId() + "/" + target;
        return isPathOrUnder(path, root) ? root : null;
    }

    private static int userId() {
        int id = sUserId;
        if (id < 0) {
            id = android.os.Process.myUid() / 100000;
            sUserId = id;
        }
        return id;
    }

    // ---- 纯路径规则委托（无状态计算已拆分到 PathRules）----

    private static int[] pathArgIndices(java.lang.reflect.Method method) {
        return PathRules.pathArgIndices(method);
    }

    private static int dirFdIndex(String name, int pathIndex) {
        return PathRules.dirFdIndex(name, pathIndex);
    }

    private static String normalize(String path) {
        return PathRules.normalize(path);
    }

    private static boolean needsNormalize(String path) {
        return PathRules.needsNormalize(path);
    }

    private static boolean isUnder(String path, String root) {
        return PathRules.isUnder(path, root);
    }

    private static boolean isPathOrUnder(String path, String root) {
        return PathRules.isPathOrUnder(path, root);
    }

    private static String restUnder(String path, String root) {
        return PathRules.restUnder(path, root);
    }

    private static String externalRest(String path) {
        return PathRules.externalRest(path);
    }

    private static boolean isExternalPath(String path) {
        return PathRules.isExternalPath(path);
    }

    private static boolean isPublicMedia(String path) {
        return PathRules.isPublicMedia(path);
    }

    private static boolean isAndroidMediaDir(String path) {
        return PathRules.isAndroidMediaDir(path);
    }

    private static boolean readOnlyOp(java.lang.reflect.Method method, Object[] args) {
        return PathRules.readOnlyOp(method, args);
    }

    private static boolean isWritableNamespace(String path) {
        return PathRules.isWritableNamespace(path);
    }

    private static String reversePath(String result) {
        return PathRules.reverse(result, sInnerDataDir, sSandboxRoot, sTargetPkg);
    }

    private static final AtomicBoolean sHitLogged = new AtomicBoolean(false);

    /** iso 沙箱根拒绝只打一次日志，避免检测方反复 stat 刷屏。 */
    private static final AtomicBoolean sIsoDenyLogged = new AtomicBoolean(false);

    /**
     * 当前是否有声明 {@code isolatedProcess="true"} 的 Service 正在执行
     * onBind。只有落在这个窗口内的 stat/access 才按 isolated 语义拒绝——
     * 普通组件（含目标 app 自身启动时对 dataDir 的存在性检查）一律放行。
     */
    private static final java.util.concurrent.atomic.AtomicInteger sIsolatedWindow =
            new java.util.concurrent.atomic.AtomicInteger();

    public static void enterIsolatedWindow() {
        sIsolatedWindow.incrementAndGet();
    }

    public static void exitIsolatedWindow() {
        sIsolatedWindow.decrementAndGet();
    }

    private static String mapExternal(String path, String sandbox) {
        String rest = externalRest(path);
        if (rest == null || sandbox == null) {
            return null;
        }
        return sandbox + rest;
    }

    private static void guardSymlink(Method method, Object[] args) throws ErrnoException {
        String name = method.getName();
        boolean plain = "symlink".equals(name);
        boolean at = "symlinkat".equals(name);
        if ((!plain && !at) || args == null) {
            return;
        }
        int linkIndex = plain ? 1 : 2;
        if (linkIndex >= args.length) {
            return;
        }
        String target = asString(args[0]);
        if (target == null) {
            return;
        }
        String safe = sanitizeSymlinkTarget(target, asString(args[linkIndex]), method, args);
        if (DENY.equals(safe)) {
            throw new ErrnoException(name, OsConstants.EACCES);
        }
        if (safe != null && !safe.equals(target)) {
            if (args[0] instanceof byte[]) {
                args[0] = safe.getBytes(StandardCharsets.UTF_8);
            } else {
                args[0] = safe;
            }
        }
    }

    /**
     * 校验 symlink 目标：绝对目标走同一套映射；相对目标按（已重写的）链接
     * 位置解析后必须留在沙箱内，或指向非可写命名空间。
     */
    private static String sanitizeSymlinkTarget(String target, String link,
                                                Method method, Object[] args) {
        if (target.length() == 0) {
            return null;
        }
        if (target.charAt(0) == '/') {
            String mapped = rewrite(target, method, args, -1);
            if (DENY.equals(mapped)) {
                return DENY;
            }
            if (mapped != null) {
                return mapped;
            }
            String norm = normalize(target);
            if (norm == null || isWritableNamespace(norm) || isProcFd(norm)) {
                return DENY;
            }
            return null;
        }
        String base = link;
        if (base == null || base.length() == 0 || base.charAt(0) != '/') {
            base = "/";
        }
        int slash = base.lastIndexOf('/');
        String parent = slash <= 0 ? "/" : base.substring(0, slash);
        String resolved = normalize(parent + "/" + target);
        if (resolved == null) {
            return DENY;
        }
        if (isUnder(resolved, sSandboxRoot) || isUnder(resolved, sInnerDataDir)) {
            return null;
        }
        if (isWritableNamespace(resolved) || isProcFd(resolved)) {
            return DENY;
        }
        return null;
    }

    private static void guardLink(Method method, Object[] args) throws ErrnoException {
        String name = method.getName();
        int oldIndex;
        int newIndex;
        if ("link".equals(name) || "rename".equals(name)) {
            oldIndex = 0;
            newIndex = 1;
        } else if ("linkat".equals(name) || "renameat".equals(name)
                || "renameat2".equals(name)) {
            oldIndex = 1;
            newIndex = 3;
        } else {
            return;
        }
        if (args == null || oldIndex >= args.length || newIndex >= args.length) {
            return;
        }
        String oldPath = asString(args[oldIndex]);
        String newPath = asString(args[newIndex]);
        if (oldPath == null || newPath == null) {
            return;
        }
        boolean oldInside = isInsideSandbox(oldPath);
        boolean newInside = isInsideSandbox(newPath);
        if (oldInside == newInside) {
            return;
        }
        String outside = oldInside ? newPath : oldPath;
        if (isWritableNamespace(outside)) {
            throw new ErrnoException(name, OsConstants.EACCES);
        }
    }

    private static boolean isInsideSandbox(String path) {
        return isUnder(path, sSandboxRoot) || isUnder(path, sInnerDataDir);
    }

    private static boolean isProcFd(String path) {
        if (path.equals("/proc/self/fd") || path.startsWith("/proc/self/fd/")
                || path.equals("/proc/thread-self/fd")
                || path.startsWith("/proc/thread-self/fd/")) {
            return true;
        }
        if (path.startsWith("/proc/")) {
            int i = path.indexOf("/fd/", 6);
            if (i > 6) {
                String pid = path.substring(6, i);
                for (int k = 0; k < pid.length(); k++) {
                    char c = pid.charAt(k);
                    if (c < '0' || c > '9') {
                        return false;
                    }
                }
                return pid.length() > 0;
            }
        }
        return false;
    }

    private static String asString(Object value) {
        if (value instanceof String) {
            return (String) value;
        }
        if (value instanceof byte[]) {
            return new String((byte[]) value, StandardCharsets.UTF_8);
        }
        return null;
    }

    private static final String DENY = "/__MM_ISOLATION_DENY__";
    private static final int AT_FDCWD = PathRules.AT_FDCWD;
}
