package com.minimundo.next.clone;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Method;

/** Loads a stored, uninstalled APK through the same Application pipeline as installed targets. */
public final class VirtualApkLoader {
    private static final String TAG = "MiniMundo";

    private VirtualApkLoader() {
    }

    public static boolean isVirtual(VirtualPackageStore store, String packageName) {
        return store != null && store.isVirtual(packageName);
    }

    /** PackageParser -> sandbox ApplicationInfo -> one LoadedApk/ContextImpl/ClassLoader. */
    public static ApkLoader.Prepared prepare(Context host, VirtualPackageStore.Record record)
            throws Exception {
        if (host == null || record == null) {
            throw new IllegalArgumentException("virtual load needs host + record");
        }
        VirtualPackageParser.VirtualManifest manifest = VirtualPackageParser.parse(record);
        if (!record.packageName.equals(manifest.packageName)) {
            throw new IllegalStateException("virtual manifest package mismatch");
        }
        ApplicationInfo ai = manifest.applicationInfo;
        Sandbox sandbox = Sandbox.of(host);
        rewriteApplicationInfo(ai, record, sandbox.dataDir());
        // 虚拟目标在系统 PMS 中不存在，早期身份准备不能再走真实安装查询。
        // 否则 ActivityThread 持有的仍是宿主信息，而 LoadedApk 持目标信息。
        CloneRuntime.prepareProcessIdentity(host, ai);
        ApkLoader.rememberPristine(ai);
        ApkLoader.configureWebViewDataDirectory(record.packageName);
        StorageEnv.reloadStorageEnv(host);
        ApkLoader.setProcessName(record.packageName);
        NativeLibs.install(ai, sandbox);
        ProviderInstaller.preRegister(host, record.packageName);

        Object thread = ActivityThreadCompat.current();
        if (thread == null) {
            throw new IllegalStateException("ActivityThread unavailable");
        }
        Object loadedApk = buildLoadedApk(thread, ai);
        ClassLoader cl = createClassLoader(record, ai, host.getClassLoader());
        if (!Reflect.set(loadedApk, "mClassLoader", cl)) {
            throw new IllegalStateException("cannot install virtual ClassLoader");
        }
        // ActivityThread.getPackageInfoNoCheck 可能先于 NativeLibs.install 创建
        // Resources。base + split 必须重新进入同一 LoadedApk 的资源路径，Activity
        // 重建出来的 Resources 才不会退回仅 base 或系统找不到包的空表。
        Reflect.set(loadedApk, "mAppDir", ai.sourceDir);
        Reflect.set(loadedApk, "mSplitAppDirs", ai.splitSourceDirs);
        Reflect.set(loadedApk, "mResDir", ai.sourceDir);
        Reflect.set(loadedApk, "mSplitResDirs", ai.splitSourceDirs);
        Reflect.set(loadedApk, "mOverlayDirs", null);
        Reflect.set(loadedApk, "mResources", null);
        NativeLibs.addFilesLibToClassLoader(cl, sandbox);
        Method create = Reflect.findMethod(Class.forName("android.app.ContextImpl"),
                "createAppContext", thread.getClass(), loadedApk.getClass());
        if (create == null) {
            throw new IllegalStateException("ContextImpl.createAppContext unavailable");
        }
        Context pluginCtx = (Context) create.invoke(null, thread, loadedApk);
        if (pluginCtx == null) {
            throw new IllegalStateException("virtual app context unavailable");
        }
        ContextIdentity.fixToHost(pluginCtx, host.getPackageName());
        Log.i(TAG, "virtual prepared: " + record.packageName + " activities="
                + manifest.activities.size() + " providers=" + manifest.providers.size());
        return new ApkLoader.Prepared(host, record.packageName, pluginCtx, loadedApk,
                cl, sandbox, manifest);
    }

    private static Object buildLoadedApk(Object thread, ApplicationInfo ai) throws Exception {
        Class<?> compatClass = Class.forName("android.content.res.CompatibilityInfo");
        Object compat = Reflect.get(compatClass, "DEFAULT_COMPATIBILITY_INFO");
        Method get = Reflect.findMethod(thread.getClass(), "getPackageInfoNoCheck",
                ApplicationInfo.class, compatClass);
        if (get == null) {
            throw new IllegalStateException("ActivityThread.getPackageInfoNoCheck unavailable");
        }
        Object loadedApk = get.invoke(thread, ai, compat);
        if (loadedApk == null) {
            throw new IllegalStateException("getPackageInfoNoCheck returned null");
        }
        return loadedApk;
    }

    private static ClassLoader createClassLoader(VirtualPackageStore.Record record,
            ApplicationInfo ai, ClassLoader parent) throws Exception {
        StringBuilder path = new StringBuilder(record.baseApk.getAbsolutePath());
        for (File split : record.splitApks) {
            path.append(File.pathSeparator).append(split.getAbsolutePath());
        }
        String dex = path.toString();
        String lib = ai.nativeLibraryDir;
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            return (ClassLoader) Class.forName("dalvik.system.DelegateLastClassLoader")
                    .getConstructor(String.class, String.class, ClassLoader.class)
                    .newInstance(dex, lib, parent);
        }
        return new dalvik.system.PathClassLoader(dex, lib, parent);
    }

    static void rewriteApplicationInfo(ApplicationInfo ai, VirtualPackageStore.Record record,
            File data) {
        data.mkdirs();
        ai.sourceDir = record.baseApk.getAbsolutePath();
        ai.publicSourceDir = ai.sourceDir;
        ai.dataDir = data.getAbsolutePath();
        ai.deviceProtectedDataDir = ai.dataDir;
        Reflect.set(ai, "credentialProtectedDataDir", ai.dataDir);
        if (ai.processName == null || ai.processName.isEmpty()) {
            ai.processName = ai.packageName;
        }
        ai.uid = android.os.Process.myUid();
        ai.enabled = true;
        ai.flags |= ApplicationInfo.FLAG_HAS_CODE | ApplicationInfo.FLAG_INSTALLED;
        Reflect.set(ai, "nativeLibraryRootDir", null);
        int count = record.splitApks.size();
        String[] paths = new String[count];
        String[] names = new String[count];
        for (int i = 0; i < count; i++) {
            paths[i] = record.splitApks.get(i).getAbsolutePath();
            // 导入器按 split_1.apk ... 保存，不能在文件名中保留 manifest 名。
            // ClassLoader/Resources 只需稳定路径；具体 split 名由 PackageParser 保留。
            names[i] = record.splitApks.get(i).getName().replaceFirst("\\.apk$", "");
        }
        ai.splitNames = count == 0 ? new String[0] : names;
        ai.splitSourceDirs = count == 0 ? null : paths;
        ai.splitPublicSourceDirs = count == 0 ? null : paths.clone();
        ai.sharedLibraryFiles = null;
        Reflect.set(ai, "primaryCpuAbi", null);
        ai.nativeLibraryDir = null;
        // 安装路径由系统生成，虚拟目标若沿用 archive parser 的缓存值会导致
        // LoadedApk 误判。source/data/split 才是本地包的真实来源。
        Reflect.set(ai, "scanSourceDir", null);
        Reflect.set(ai, "scanPublicSourceDir", null);
        Reflect.set(ai, "credentialProtectedDataDir", ai.dataDir);
        Reflect.set(ai, "networkSecurityConfigRes", 0);
    }
}
