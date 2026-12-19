package com.minimundo.next.clone;

import android.content.Context;
import android.content.ContextWrapper;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 外部存储沙箱定位与环境改写（从 {@link ApkLoader} 拆出）。
 *
 * <p>沙箱根 = &lt;壳可写目录&gt;/scopedStorage/&lt;目标包&gt;：app 视角的外部存储根，
 * 每个目标独立一层。优先 obb（归壳包名所有，卸载自动清理），依次回退 external
 * files、私有 files、cache；部分 ROM 在 scoped storage 下不给 obb 写权限，
 * 以"能否创建目录"作为可用性判据。</p>
 *
 * <p>路径必须只定一次：早期实现每次调用都重新探测可写性，obb 一旦瞬时不可写
 * 就会回退到 files，同一进程里 {@code IoRedirect}、{@code Environment}、
 * {@code CloneContext} 拿到两个不同的根，外部目录出现两套树。</p>
 *
 * <p>A14 上 {@code Environment.initForCurrentUser()} 不足以改写 Java 层结果：
 * {@code ContextImpl} 会把 {@code mExternalDirsForApp/ForMedia} 缓存下来，
 * 在进程启动时（重载之前）就定格成 {@code /storage/emulated/0}。因此除环境
 * 变量外，这里还直接改写 {@code UserEnvironment} 与目标 ContextImpl 的缓存
 * 数组（对齐 Mundo 的 {@code Lm31}+{@code Lxx0.d()} 组合）。</p>
 */
public final class StorageEnv {

    private static final String TAG = "MiniMundo";

    /** app 可见的外部存储真实根。 */
    private static final String REAL_ROOT = "/storage/emulated/0";

    /** &lt;壳可写目录&gt;/scopedStorage，进程内只定一次。 */
    private static volatile File sBase;

    /** &lt;scopedStorage&gt;/&lt;目标包&gt;，进程内只定一次。 */
    private static volatile File sRoot;

    private StorageEnv() {
    }

    /**
     * 外部存储沙箱基目录 = &lt;壳可写目录&gt;/scopedStorage。优先 obb（归壳包名
     * 所有，卸载自动清理），依次回退 external files、私有 files、cache。
     * 结果进程内缓存：换根会让同一目标出现两套外部目录。
     */
    public static File storageSandbox(Context host) {
        File cached = sBase;
        if (cached != null) {
            return cached;
        }
        synchronized (StorageEnv.class) {
            if (sBase != null) {
                return sBase;
            }
            File[] bases = {
                    safeDir(() -> host.getObbDir()),
                    safeDir(() -> host.getExternalFilesDir(null)),
                    safeDir(() -> host.getFilesDir()),
                    safeDir(() -> host.getCacheDir()),
            };
            File chosen = null;
            for (File base : bases) {
                if (base == null) {
                    continue;
                }
                File candidate = new File(base, "scopedStorage");
                try {
                    if ((candidate.exists() || candidate.mkdirs())
                            && candidate.isDirectory() && candidate.canWrite()) {
                        chosen = candidate;
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (chosen == null) {
                chosen = new File(host.getFilesDir(), "scopedStorage");
                //noinspection ResultOfMethodCallIgnored
                chosen.mkdirs();
            }
            sBase = chosen;
            Log.i(TAG, "external sandbox base -> " + chosen.getAbsolutePath());
            return chosen;
        }
    }

    /**
     * 目标专属外部根 = scopedStorage/&lt;目标包&gt;。app 视角的外部存储根
     * 即此目录，每个目标独立一层，多目标互不可见。
     */
    public static File externalRoot(Context host) {
        File cached = sRoot;
        if (cached != null) {
            return cached;
        }
        synchronized (StorageEnv.class) {
            if (sRoot == null) {
                String target = CloneConfig.target();
                if (target == null || target.length() == 0) {
                    target = host.getPackageName();
                }
                sRoot = new File(storageSandbox(host), target);
            }
            return sRoot;
        }
    }

    /**
     * 外部存储环境变量重载 + Java 层缓存改写。
     *
     * <p>EXTERNAL_STORAGE 指向 {@code <scopedStorage>/<目标包名>}（原生库
     * getenv 同源），随后 {@code initForCurrentUser()} 让新建的
     * {@code UserEnvironment} 吃这个变量；再直接改写已有
     * {@code UserEnvironment} 与目标 ContextImpl 的 File[] 缓存，覆盖
     * "值在重载前就被定格"的情形。</p>
     */
    static void reloadStorageEnv(Context host) {
        try {
            File sandbox = externalRoot(host);
            //noinspection ResultOfMethodCallIgnored
            sandbox.mkdirs();
            precreate(sandbox);
            android.system.Os.setenv("EXTERNAL_STORAGE", sandbox.getAbsolutePath(), true);
            android.system.Os.unsetenv("EMULATED_STORAGE_TARGET");
            android.system.Os.unsetenv("SECONDARY_STORAGE");
            Method init = android.os.Environment.class
                    .getDeclaredMethod("initForCurrentUser");
            init.setAccessible(true);
            init.invoke(null);
            rewriteEnvironmentUser(sandbox);
            String envDir;
            try {
                envDir = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
            } catch (Throwable t) {
                envDir = "?";
            }
            Log.i(TAG, "storage env reloaded: EXTERNAL_STORAGE=" + sandbox.getAbsolutePath()
                    + " envDir=" + envDir);
        } catch (Throwable t) {
            Log.w(TAG, "storage env reload failed", t);
        }
    }

    /**
     * 把某个 Context 及其底层 ContextImpl 的外部目录缓存映射到沙箱。
     *
     * <p>只处理包名等于当前目标的 ContextImpl：进程里同时存在壳自身的
     * Context，改错会把壳的失败页也拖进沙箱。</p>
     */
    public static void applyToContext(Context context, File root) {
        if (context == null || root == null) {
            return;
        }
        try {
            Object impl = implOf(context);
            if (impl == null) {
                return;
            }
            Object pkg = Reflect.get(impl, "mPackageName");
            String target = CloneConfig.target();
            if (!(pkg instanceof String) || target == null || !target.equals(pkg)) {
                return;
            }
            rewriteFileArrays(impl, root, "mExternal");
        } catch (Throwable t) {
            Log.w(TAG, "external dirs patch failed", t);
        }
    }

    /** 统一预建目标外部标准树，减少首次 ensure 的确定性。 */
    private static void precreate(File root) {
        String target = CloneConfig.target();
        if (target == null || target.length() == 0) {
            return;
        }
        for (String seg : new String[]{
                "Android/data/" + target,
                "Android/data/" + target + "/files",
                "Android/data/" + target + "/cache",
                "Android/media/" + target,
                "Android/obb/" + target}) {
            //noinspection ResultOfMethodCallIgnored
            new File(root, seg).mkdirs();
        }
    }

    /**
     * 改写 {@code UserEnvironment} 里的外部目录数组。
     *
     * <p>按内容判定：只替换以 {@code /storage/emulated/0} 开头的项，保留卷
     * 数量与顺序，未知形态原样不动。</p>
     */
    private static void rewriteEnvironmentUser(File root) {
        try {
            Field f = android.os.Environment.class.getDeclaredField("sCurrentUser");
            f.setAccessible(true);
            Object user = f.get(null);
            if (user == null) {
                return;
            }
            rewriteFileArrays(user, root, "mExternal");
        } catch (Throwable t) {
            Log.w(TAG, "Environment user rewrite skipped", t);
        }
    }

    private static Object implOf(Context context) {
        Object cur = context;
        for (int i = 0; i < 8 && cur instanceof ContextWrapper; i++) {
            Context base = ((ContextWrapper) cur).getBaseContext();
            if (base == null || base == cur) {
                break;
            }
            cur = base;
        }
        return cur instanceof Context ? cur : null;
    }

    /**
     * 把对象上名字以 {@code prefix} 开头的 File[] 字段按前缀映射到沙箱。
     *
     * <p>不假设字段语义（根 / Android/data/&lt;pkg&gt; / .../files 都可能），
     * 只做"真实前缀 → 沙箱前缀"的等价替换。</p>
     */
    private static void rewriteFileArrays(Object owner, File root, String prefix) {
        String sandbox = root.getAbsolutePath();
        for (Class<?> c = owner.getClass(); c != null && c != Object.class;
                c = c.getSuperclass()) {
            Field[] fields = c.getDeclaredFields();
            for (Field f : fields) {
                if (!f.getType().isArray()
                        || f.getType().getComponentType() != File.class
                        || !f.getName().startsWith(prefix)) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object value = f.get(owner);
                    if (!(value instanceof File[])) {
                        continue;
                    }
                    File[] dirs = (File[]) value;
                    for (int i = 0; i < dirs.length; i++) {
                        String mapped = mapPath(dirs[i], sandbox);
                        if (mapped != null) {
                            dirs[i] = new File(mapped);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String mapPath(File dir, String sandbox) {
        if (dir == null) {
            return null;
        }
        String p = dir.getAbsolutePath();
        if (p.equals(REAL_ROOT)) {
            return sandbox;
        }
        if (p.startsWith(REAL_ROOT + "/")) {
            return sandbox + p.substring(REAL_ROOT.length());
        }
        return null;
    }

    private interface DirSupplier {
        File get();
    }

    private static File safeDir(DirSupplier supplier) {
        try {
            return supplier.get();
        } catch (Throwable t) {
            return null;
        }
    }
}
