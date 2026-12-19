package com.minimundo.next.clone;

import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 目标 app 原生库落地（与 Mundo ky0 同款：框架 {@link NativeLibraryHelper}
 * 按 ABI 提取，隐藏 API 由 HiddenApiGate 豁免）。
 *
 * <p>克隆进程里目标 apk 是以 "other apk" 身份创建的类加载器，其 linker
 * namespace 只放行 &lt;目标 nativeLibraryDir&gt; 与 /data，看不到系统
 * namespace 里的 /system/lib64、/product_h/lib64。原生依赖一旦被系统同名库
 * 遮蔽（SoLoader 的 ApkSoSource 会主动跳过"系统已有"的 DSO，如
 * libc++_shared.so），按名字加载就会撞上 "not accessible for the namespace"
 * 直接 FATAL。</p>
 *
 * <p>对策是把目标全部可控的原生库收敛到 /data 下，并让三条加载链路都能搜到：
 * </p>
 * <ol>
 *   <li>类加载器 namespace 的搜索路径——把 {@code ApplicationInfo.nativeLibraryDir}
 *   改指沙箱 lib 目录（类加载器创建前生效）；</li>
 *   <li>SoLoader 的 application source——同一字段，SoLoader init 时读取；</li>
 *   <li>{@code DexPathList.findLibrary}（System.loadLibrary 兜底链路）——把沙箱
 *   lib 目录反射补进目标类加载器的 nativeLibraryDirectories/nativeLibraryPathElements
 *   （Android 运行时禁止 set java.library.path，只能改 DexPathList）。</li>
 * </ol>
 *
 * <p>落点统一在 {@code <sandbox>/files/lib/<abi>}（见 {@link Sandbox#libDir}）：
 * 目标 app 运行期自解压的自定义格式库（如 assets/lib.zip.lzma 热更新包）经 IO
 * 重定向写到同一目录，SoLoader/DexPathList 天然覆盖运行期追加的库
 * （libmmkv.so 这类 apk 内与预装目录都不存在的业务库）——这正是 Mundo 不做
 * 预提取也能跑通自定义 so 包的原因。</p>
 *
 * <p>提取来源：apk（base + splits）内 {@code lib/<abi>} 标准 DSO（框架
 * NativeLibraryHelper 完成）、原 nativeLibraryDir（预装 app 的 /preload 解包
 * 目录）整体拷贝、系统目录同名兜底（libc++_shared.so）。</p>
 */
public final class NativeLibs {

    private static final String TAG = "MiniMundo";
    private static final int BUFFER = 32 * 1024;

    /**
     * 单个 so 与整次装载的落盘上限。APK 导入阶段限制的是压缩包大小，so 解压后
     * 可能远大于压缩体积；不设上限时一个恶意/损坏的包可以在解包阶段写满用户
     * 数据分区（zip bomb 的常见变体）。
     */
    private static final long MAX_LIB_ENTRY_BYTES = 64L * 1024 * 1024;
    private static final long MAX_LIBS_TOTAL_BYTES = 512L * 1024 * 1024;
    /**
     * 本进程是否已把 nativeLibraryDir 改指沙箱（{@link #install} 成功提取后置位）。
     *
     * <p>已安装目标默认保留系统给的 real path：壳（360 / 易盾 / 乐固）会拿
     * {@code ApplicationInfo.nativeLibraryDir}、{@code sourceDir}、
     * {@code primaryCpuAbi} 与真实安装记录比对，改指沙箱等于自报"被二次打包"。
     * 只有系统路径不可用（未安装/预装解包目录缺失）时才回退到沙箱提取。</p>
     */
    private static volatile boolean sandboxMode;

    /**
     * 本进程当前目标是否走"已安装真实路径"模式（ApkLoader 装载时判定）。
     * AmHook 据此决定 provider authority 重定向策略：真实安装目标在系统侧有
     * 真实 provider 响应（360 jiagu 在 attachBaseContext 里查自身 provider
     * 就是靠它拿 binder），重定向到占坑 stub 会让壳拿空 binder 主动退出。
     */
    private static volatile boolean installedPathsActive;

    private NativeLibs() {
    }

    /** nativeLibraryDir 是否指向沙箱（{@link #install} 提取成功后才为 true）。 */
    public static boolean sandboxMode() {
        return sandboxMode;
    }

    /** 当前进程是否按已安装目标真实路径运行（供 AmHook 等跨包判定）。 */
    public static boolean installedPathsActive() {
        return installedPathsActive;
    }

    /** 由 ApkLoader 在保留真实路径分支置位，只置一次。 */
    static void markInstalledPathsActive() {
        installedPathsActive = true;
    }

    /**
     * 是否可以直接用已安装目标的真实原生库目录：sourceDir 可读、
     * nativeLibraryDir 存在且不是沙箱目录。
     */
    public static boolean useInstalledPaths(ApplicationInfo ai) {
        if (ai == null || sandboxMode) {
            return false;
        }
        String sourceDir = ai.sourceDir;
        String libDir = ai.nativeLibraryDir;
        if (sourceDir == null || !new File(sourceDir).canRead()) {
            return false;
        }
        if (libDir == null || libDir.length() == 0) {
            // 目标没有原生库（纯 Java app）时同样不需要沙箱。
            return true;
        }
        File dir = new File(libDir);
        return dir.isAbsolute() && dir.isDirectory() && dir.canRead();
    }

    /**
     * 解出目标原生库并改写 nativeLibraryDir。必须在
     * {@code LoadedApk.getClassLoader()} 之前调用——类加载器的 linker
     * namespace 在创建时就固定了库搜索路径。
     */
    public static void install(ApplicationInfo ai, Sandbox sandbox) {
        if (ai == null || sandbox == null) {
            return;
        }
        String abi = resolveAbi(ai);
        if (abi == null || abi.length() == 0) {
            Log.w(TAG, "unknown primary abi, native libs untouched");
            return;
        }
        String genuineAbi = ai != null ? (String) Reflect.get(ai, "primaryCpuAbi") : null;
        File libDir = sandbox.libDir(abi);
        // 原 nativeLibraryDir 必须在改写前保存：预装 app 的原生库实际落在这里
        // （如 /preload/app/<x>/lib/arm64），apk 内通常只留未压缩的一部分。
        String originalLibDir = ai.nativeLibraryDir;
        int apks = 0;
        long[] extractedBytes = {0L};
        try {
            for (String source : sourceDirs(ai)) {
                apks += copyApkLibs(new File(source), libDir, abi, extractedBytes);
                if (extractedBytes[0] >= MAX_LIBS_TOTAL_BYTES) {
                    Log.w(TAG, "native lib extraction capped at " + extractedBytes[0] + " bytes");
                    break;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "native lib install failed", t);
        }
        int total = countLibs(libDir);
        if (total > 0) {
            sandboxMode = true;
            // 只解压 apk 声明的库，不再整目录搬运、也不再兜底拷系统 libc++。
            // Hunter 的 APK 完整性清单按 expectedExtractedNativeLibraries
            // 逐名比对沙箱目录，多一个 libc++_shared.so 就是一条 MISMATCH。
            ai.nativeLibraryDir = libDir.getAbsolutePath();
            // 与 nativeLibraryDir 保持同一 ABI。真实 primaryCpuAbi 与进程位数
            // 一致时就是它（与已安装应用完全同值），否则是进程 ABI——加固壳
            // 按这个字段选载荷位数，和目录不一致会直接走异常分支。
            Reflect.set(ai, "primaryCpuAbi", abi);
            Log.i(TAG, "native libs -> " + libDir.getAbsolutePath()
                    + " (total=" + total + ", apk=" + apks + ")"
                    + (abi.equals(genuineAbi) ? "" : ", primaryCpuAbi "
                    + genuineAbi + " -> " + abi));
        } else {
            Log.w(TAG, "no native lib extracted for " + abi);
            // 包里有 so、却没有与当前进程位数匹配的那一套：这不是"纯 Java 应用"，
            // 而是 ABI 不兼容（典型是 64 位进程装 32 位-only 包）。继续装载只会
            // 在 System.loadLibrary 处抛 UnsatisfiedLinkError，不如在 prepare 阶段
            // 给出可读原因，宿主失败页能直接展示。
            if (hasNativeLibs(ai)) {
                throw new IllegalStateException("目标仅提供 "
                        + (want64Bit() ? "32" : "64")
                        + " 位原生库，当前进程为 " + (want64Bit() ? "64" : "32")
                        + " 位，无法装载（" + abi + "）");
            }
        }
    }

    /** 目标任意 split 里是否存在 lib/**.so（只用于 ABI 失败时的判定）。 */
    private static boolean hasNativeLibs(ApplicationInfo ai) {
        for (String source : sourceDirs(ai)) {
            java.util.zip.ZipFile zip = null;
            try {
                zip = new java.util.zip.ZipFile(new File(source));
                java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (name.startsWith("lib/") && name.endsWith(".so")) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                close(zip);
            }
        }
        return false;
    }

    /**
     * 把沙箱 lib 目录反射补进目标类加载器的 DexPathList。LoadedApk 构造
     * PathClassLoader 时通常已把 nativeLibraryDir 传进去（见
     * {@link Sandbox#libDir} 的统一落点设计），本方法作为 ROM 差异下的兜底；
     * 目录已在列表中时为 no-op。
     */
    public static void addFilesLibToClassLoader(ClassLoader cl, Sandbox sandbox) {
        if (cl == null || sandbox == null) {
            return;
        }
        try {
            String abi = primaryAbi();
            if (abi == null || abi.length() == 0) {
                return;
            }
            File dir = sandbox.libDir(abi);
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            if (!patchDexPathList(cl, dir)) {
                Log.v(TAG, "dex pathList patch skipped (not a BaseDexClassLoader)");
                return;
            }
            Log.i(TAG, "classloader lib dir -> " + dir.getAbsolutePath());
        } catch (Throwable t) {
            Log.w(TAG, "add classloader lib dir failed", t);
        }
    }

    /**
     * 单 apk 的 so 提取（Mundo ky0.c 同款三连）：Handle.create →
     * findSupportedAbi → copyNativeBinaries。只查询当前进程位数对应的 ABI，
     * apk 不含该 ABI 时返回 0（避免把异位宽 so 拷进主 abi 目录，findLibrary
     * 按名命中错误 ELF class 的文件后 dlopen 直接失败）。
     */
    /**
     * 只解 apk 内 {@code lib/<abi>/*.so}，逐个设置 644（去掉可执行位）。
     *
     * <p>不再走 {@code NativeLibraryHelper.copyNativeBinaries}：它会保留或重置
     * 文件模式，实测解出的库带 0755；Hunter 的 APK 完整性检查把"私有目录里
     * 的可执行 so"记为 unsafe metadata。也不再追加 apk 未声明的库——清单按
     * expected/actual 逐名比对，多一个就是一条 MISMATCH。</p>
     */
    private static int copyApkLibs(File apk, File libDir, String abi, long[] totalBytes) {
        if (!apk.isFile()) {
            return 0;
        }
        String prefix = "lib/" + abi + "/";
        ZipFile zip = null;
        int count = 0;
        try {
            zip = new ZipFile(apk);
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory() || !name.startsWith(prefix) || !name.endsWith(".so")) {
                    continue;
                }
                String base = name.substring(prefix.length());
                if (base.indexOf('/') >= 0 || base.length() == 0) {
                    continue;
                }
                long declared = entry.getSize();
                if (declared > MAX_LIB_ENTRY_BYTES) {
                    Log.w(TAG, "skip oversized native lib: " + name + " (" + declared + " bytes)");
                    continue;
                }
                long remaining = MAX_LIBS_TOTAL_BYTES - totalBytes[0];
                if (remaining <= 0) {
                    break;
                }
                long limit = Math.min(MAX_LIB_ENTRY_BYTES, remaining);
                //noinspection ResultOfMethodCallIgnored
                libDir.mkdirs();
                long written = copyStream(zip.getInputStream(entry), new File(libDir, base), limit);
                totalBytes[0] += written;
                count++;
            }
        } catch (Throwable t) {
            Log.w(TAG, "native lib copy failed: " + apk, t);
        } finally {
            close(zip);
        }
        return count > 0 ? 1 : 0;
    }

    /** 写入并在落盘后收紧权限：可读、不可执行（等价 0644）。 */
    private static long copyStream(InputStream in, File dest, long maximum) throws Exception {
        File tmp = new File(dest.getPath() + ".tmp");
        FileOutputStream out = null;
        long total = 0;
        try {
            out = new FileOutputStream(tmp);
            byte[] buf = new byte[BUFFER];
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maximum) {
                    throw new java.io.IOException("native lib exceeds limit: " + dest.getName());
                }
                out.write(buf, 0, n);
            }
            out.flush();
            out.close();
            out = null;
            if (dest.exists() && !dest.delete()) {
                throw new java.io.IOException("cannot replace " + dest);
            }
            if (!tmp.renameTo(dest)) {
                throw new java.io.IOException("cannot rename " + dest);
            }
            //noinspection ResultOfMethodCallIgnored
            dest.setReadable(true, false);
            //noinspection ResultOfMethodCallIgnored
            dest.setExecutable(false, false);
            //noinspection ResultOfMethodCallIgnored
            dest.setWritable(false, false);
        } finally {
            close(in);
            close(out);
            if (tmp.exists() && !dest.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
        return total;
    }

    private static boolean patchDexPathList(ClassLoader cl, File dir) {
        Object pathList = Reflect.get(cl, "pathList");
        if (pathList == null) {
            return false;
        }
        boolean added = false;
        Object dirs = Reflect.get(pathList, "nativeLibraryDirectories");
        if (dirs instanceof List) {
            List<File> list = (List<File>) dirs;
            if (!list.contains(dir)) {
                try {
                    list.add(dir);
                    added = true;
                } catch (Throwable ignored) {
                }
                if (!added) {
                    List<File> copy = new ArrayList<>(list);
                    copy.add(dir);
                    added = Reflect.set(pathList, "nativeLibraryDirectories", copy);
                }
            } else {
                added = true;
            }
        } else if (dirs instanceof File[]) {
            File[] old = (File[]) dirs;
            boolean has = false;
            for (File f : old) {
                if (dir.equals(f)) {
                    has = true;
                    break;
                }
            }
            if (!has) {
                File[] copy = new File[old.length + 1];
                System.arraycopy(old, 0, copy, 0, old.length);
                copy[old.length] = dir;
                added = Reflect.set(pathList, "nativeLibraryDirectories", copy);
            } else {
                added = true;
            }
        }
        if (!added) {
            return false;
        }
        rebuildPathElements(pathList);
        return true;
    }

    /**
     * 按 nativeLibraryDirectories 重建 nativeLibraryPathElements（API 24+ 的
     * findLibrary 走的是 elements）。ROM 缺 makePathElements(List) 时跳过，
     * 仅目录列表生效。
     */
    private static void rebuildPathElements(Object pathList) {
        try {
            Object dirs = Reflect.get(pathList, "nativeLibraryDirectories");
            if (!(dirs instanceof List)) {
                return;
            }
            Method m = Reflect.findMethod(pathList.getClass(),
                    "makePathElements", List.class);
            if (m == null) {
                return;
            }
            Object elements = m.invoke(null, dirs);
            if (elements != null) {
                Reflect.set(pathList, "nativeLibraryPathElements", elements);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 已落地的库目录（供 ApplicationInfo 对齐时复用）。当前落点是
     * {@code <dataDir>/files/lib/<abi>}（app 自解压同目录，见
     * {@link Sandbox#libDir}）；旧会话的 {@code <dataDir>/lib/<abi>} 作为
     * 连续性回退一并识别。
     */
    public static File existingLibDir(File dataDir) {
        if (dataDir == null) {
            return null;
        }
        String abi = primaryAbi();
        if (abi == null || abi.length() == 0) {
            return null;
        }
        File filesLib = new File(new File(dataDir, "files/lib"), abi);
        if (countLibs(filesLib) > 0) {
            return filesLib;
        }
        File legacyLib = new File(new File(dataDir, "lib"), abi);
        return countLibs(legacyLib) > 0 ? legacyLib : null;
    }

    /**
     * 进程主 ABI。必须与宿主进程位数一致：32 位进程的 namespace 里放
     * arm64 目录会先命中错误 ELF class 的文件，dlopen 直接失败。
     */
    static String primaryAbi() {
        String[] abis = null;
        try {
            abis = Build.SUPPORTED_ABIS;
        } catch (Throwable ignored) {
        }
        if (abis != null && abis.length > 0) {
            boolean want64 = want64Bit();
            for (String abi : abis) {
                if (abi != null && abi.length() > 0 && is64Bit(abi) == want64) {
                    return abi;
                }
            }
            return abis[0];
        }
        return Build.CPU_ABI;
    }

    /**
     * 目标实际可用的 ABI：真实 {@code primaryCpuAbi} 与进程位数一致时直接沿用
     * （与已安装应用的取值同源，加固壳按它选 32/64 位载荷），否则退回进程 ABI。
     *
     * <p>两者位数不一致时只能以进程为准：内核里的进程位数在 zygote fork 时
     * 就定死了，把 32 位库塞进 64 位进程 dlopen 必然失败。</p>
     */
    static String resolveAbi(ApplicationInfo ai) {
        String genuine = ai == null ? null : (String) Reflect.get(ai, "primaryCpuAbi");
        if (genuine != null && genuine.length() > 0) {
            try {
                if (is64Bit(genuine) == want64Bit()) {
                    return genuine;
                }
            } catch (Throwable ignored) {
            }
        }
        return primaryAbi();
    }

    private static boolean want64Bit() {
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                return android.os.Process.is64Bit();
            } catch (Throwable ignored) {
            }
        }
        // API 21/22 无 is64Bit：zygote 机型 primary abi 即进程位数
        String[] abis = null;
        try {
            abis = Build.SUPPORTED_ABIS;
        } catch (Throwable ignored) {
        }
        return abis != null && abis.length > 0 && is64Bit(abis[0]);
    }

    private static Set<String> sourceDirs(ApplicationInfo ai) {
        Set<String> dirs = new LinkedHashSet<>();
        add(dirs, ai.sourceDir);
        add(dirs, ai.publicSourceDir);
        if (ai.splitSourceDirs != null) {
            for (String s : ai.splitSourceDirs) {
                add(dirs, s);
            }
        }
        if (ai.splitPublicSourceDirs != null) {
            for (String s : ai.splitPublicSourceDirs) {
                add(dirs, s);
            }
        }
        return dirs;
    }

    private static void add(Set<String> dirs, String path) {
        if (path != null && path.length() > 0) {
            dirs.add(path);
        }
    }

    private static boolean is64Bit(String abi) {
        return abi != null && abi.contains("64");
    }

    private static int countLibs(File libDir) {
        if (libDir == null) {
            return 0;
        }
        String[] names = libDir.list();
        if (names == null) {
            return 0;
        }
        int n = 0;
        for (String name : names) {
            if (name.endsWith(".so")) {
                n++;
            }
        }
        return n;
    }

    private static void close(ZipFile zip) {
        if (zip != null) {
            try {
                zip.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void close(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void close(FileOutputStream out) {
        if (out != null) {
            try {
                out.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
