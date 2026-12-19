package com.minimundo.next.clone;

import android.content.Context;

import java.io.File;

/**
 * 克隆沙箱目录。
 *
 * <p>目标 app 以宿主 uid 运行，真实 dataDir 仍是宿主自己的，但目标内的私有
 * 文件需要隔离区，避免不同目标/不同次装载互相踩数据。装载时把这些目录注入
 * LoadedApk，由框架自身读取。</p>
 */
public final class Sandbox {

    private final File root;

    private Sandbox(File root) {
        this.root = root;
        ensureStandardDirs();
    }

    /**
     * 预建标准子目录。ContextImpl 的 getXXXDir 系列会自动 mkdirs，但目标 app
     * 的很多组件会直接拼路径访问（缺少目录时可能出现
     * SQLiteCantOpenDatabaseException），因此目录必须先创建。
     */
    private void ensureStandardDirs() {
        try {
            //noinspection ResultOfMethodCallIgnored
            root.mkdirs();
            for (String name : new String[]{
                    "files", "cache", "code_cache", "no_backup",
                    "shared_prefs", "databases"}) {
                //noinspection ResultOfMethodCallIgnored
                new File(root, name).mkdirs();
            }
        } catch (Throwable ignored) {
        }
    }

    public static Sandbox of(Context host) {
        // /data/user/0/<引擎>/app_data_anon/<目标包>/<userId>
        // （即 Context.getDir("data_anon/<pkg>/<userId>") 的产物）。加固包
        // （360 jiagu）按 <dataDir>/.jiagu 布局解压 so，例如：
        //   /data/user/0/C.O/app_data_anon/info.red.virtual/0/.jiagu/libjiagu_64.so
        //
        // 目标未配置时用宿主包名占位：直接拼 null 会落出 "app_data_anon/null/0"
        // 这种既不是目标也不是宿主的第三套目录，后续切换目标还会残留。
        String pkg = CloneConfig.target();
        if (pkg == null || pkg.isEmpty()) {
            pkg = host.getPackageName();
        }
        File root = new File(host.getDataDir(),
                "app_data_anon/" + pkg + "/" + (android.os.Process.myUid() / 100000));
        return new Sandbox(root);
    }

    public File root() {
        return root;
    }

    /** 应用私有数据目录（加固包的 .jiagu 解压在它下面），与 Mundo 一致即沙箱根本身。 */
    public File dataDir() {
        return root;
    }

    public File filesDir() {
        return dir("files");
    }

    public File cacheDir() {
        return dir("cache");
    }

    public File externalCacheDir() {
        return dir("cache-ext");
    }

    public File databasesDir() {
        return dir("databases");
    }

    public File sharedPrefsDir() {
        return dir("shared_prefs");
    }

    public File codeCacheDir() {
        return dir("code_cache");
    }

    public File noBackupDir() {
        return dir("no_backup");
    }

    /**
     * 目标 apk 原生库的沙箱落地点（按 ABI 分目录）。
     *
     * <p>放在 {@code files/lib/<abi>} 而非根下独立目录：IO 重定向把目标
     * app 自己的原生库解包（Pangle 等热更新方案写到
     * {@code <dataDir>/files/lib/<abi>}）也落在同一目录，三条加载链
     * （类加载器 namespace、SoLoader 的 nativeLibraryDir、DexPathList）
     * 因此天然看到 app 运行期追加的库，无需监听解包时机。</p>
     */
    public File libDir(String abi) {
        return dir("files/lib/" + abi);
    }

    private File dir(String name) {
        File f = new File(root, name);
        //noinspection ResultOfMethodCallIgnored
        f.mkdirs();
        return f;
    }
}
