package com.minimundo.next.clone;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.junit.Test;

/**
 * 换绑用的 ActivityInfo 必须带着装载期的沙箱路径（Mundo {@code yy0.d} 等价物）。
 *
 * <p>PMS 返回的 ActivityInfo 自带一份未改写的 ApplicationInfo，ActivityThread
 * 会用它在 Activity 侧再建一个 LoadedApk；路径不搬就会和 Application 侧分叉。</p>
 */
public class TargetInfoPatchTest {

    /** 模拟 LoadedApk（只需要 mApplicationInfo 字段）。 */
    static class FakeLoadedApk {
        public final ApplicationInfo mApplicationInfo;

        FakeLoadedApk(ApplicationInfo info) {
            this.mApplicationInfo = info;
        }
    }

    /**
     * 公开 SDK 的 ApplicationInfo 没有这些隐藏字段；测试用同名公开字段的
     * 子类承载，Reflect 沿类层次查找时优先命中子类字段，语义与真机一致。
     */
    static class FakeApplicationInfo extends ApplicationInfo {
        public String credentialProtectedDataDir;
        public String nativeLibraryRootDir;
        public String scanSourceDir;
        public String scanPublicSourceDir;
        public String primaryCpuAbi;
        public java.util.List<?> sharedLibraryInfos;
        public Object classLoader;
        public Object resources;
    }

    /**
     * 框架类一律裸分配：android-all 的 ApplicationInfo 构造函数会走
     * SystemClock.uptimeMillis()（native），离线 JVM 里必然 UnsatisfiedLinkError。
     */
    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> type) {
        try {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            Object unsafe = f.get(null);
            Method m = sun.misc.Unsafe.class.getMethod("allocateInstance", Class.class);
            return (T) m.invoke(unsafe, type);
        } catch (Throwable t) {
            throw new AssertionError("allocate " + type.getName() + " failed", t);
        }
    }

    private static ApkLoader.Loaded loadedWith(ApplicationInfo target) {
        return new ApkLoader.Loaded("com.host", "com.target", null, null,
                new FakeLoadedApk(target), null);
    }

    private static ApplicationInfo targetInfo() {
        ApplicationInfo ai = alloc(FakeApplicationInfo.class);
        ai.packageName = "com.target";
        ai.dataDir = "/data/user/0/com.host/app_data_anon/com.target/0";
        ai.deviceProtectedDataDir = "/data/user_de/0/com.host/app_data_anon/com.target/0";
        ai.sourceDir = "/data/user/0/com.host/app_data_anon/com.target/0/base.apk";
        ai.publicSourceDir = ai.sourceDir;
        ai.nativeLibraryDir = "/data/user/0/com.host/app_data_anon/com.target/0/lib/arm64";
        ai.processName = "com.target";
        ai.splitSourceDirs = new String[]{ai.sourceDir};
        ai.splitPublicSourceDirs = new String[]{ai.sourceDir};
        ai.splitNames = new String[]{"config.arm64_v8a"};
        Reflect.set(ai, "primaryCpuAbi", "arm64-v8a");
        ai.sharedLibraryFiles = new String[]{"/system/framework/org.apache.http.legacy.jar"};
        Reflect.set(ai, "sharedLibraryInfos", new java.util.ArrayList<>());        return ai;
    }

    @Test
    public void copiesSandboxPathsIntoActivityInfo() {
        ApplicationInfo target = targetInfo();
        ApkLoader.Loaded loaded = loadedWith(target);

        ActivityInfo info = alloc(ActivityInfo.class);
        info.packageName = "com.target";
        info.name = "com.target.MainActivity";
        info.applicationInfo = alloc(FakeApplicationInfo.class);
        info.applicationInfo.packageName = "com.target";

        loaded.patchInfo(info);

        ApplicationInfo patched = info.applicationInfo;
        assertEquals(target.dataDir, patched.dataDir);
        assertEquals(target.deviceProtectedDataDir, patched.deviceProtectedDataDir);
        assertEquals(target.sourceDir, patched.sourceDir);
        assertEquals(target.publicSourceDir, patched.publicSourceDir);
        assertEquals(target.nativeLibraryDir, patched.nativeLibraryDir);
        assertEquals(target.processName, patched.processName);
        assertArrayEquals(target.splitSourceDirs, patched.splitSourceDirs);
        assertArrayEquals(target.splitNames, patched.splitNames);
        assertEquals(Reflect.get(target, "primaryCpuAbi"), Reflect.get(patched, "primaryCpuAbi"));
        assertArrayEquals(target.sharedLibraryFiles, patched.sharedLibraryFiles);
        assertEquals(Reflect.get(target, "sharedLibraryInfos"),
                Reflect.get(patched, "sharedLibraryInfos"));
    }

    @Test
    public void leavesMissingPrimaryCpuAbiAlone() {
        ApplicationInfo target = alloc(FakeApplicationInfo.class);
        target.nativeLibraryDir = "/sandbox/lib/arm64-v8a";
        ApkLoader.Loaded loaded = loadedWith(target);

        ActivityInfo info = alloc(ActivityInfo.class);
        info.applicationInfo = alloc(FakeApplicationInfo.class);
        Reflect.set(info.applicationInfo, "primaryCpuAbi", "armeabi-v7a");

        loaded.patchInfo(info);

        assertEquals("armeabi-v7a", Reflect.get(info.applicationInfo, "primaryCpuAbi"));
    }

    @Test
    public void leavesMissingFieldsAlone() {
        ApplicationInfo target = alloc(ApplicationInfo.class);
        target.dataDir = "/sandbox";
        ApkLoader.Loaded loaded = loadedWith(target);

        ActivityInfo info = alloc(ActivityInfo.class);
        info.applicationInfo = alloc(ApplicationInfo.class);
        info.applicationInfo.nativeLibraryDir = "/data/app/com.target/lib";

        loaded.patchInfo(info);

        assertEquals("/sandbox", info.applicationInfo.dataDir);
        assertEquals("/data/app/com.target/lib", info.applicationInfo.nativeLibraryDir);
    }


    /**
     * 加固壳把 sourceDir 改成不可读伪路径后（np.protect 反 dump），换绑前必须
     * 回写成真实 apk，否则 Activity 的 Resources 建不出来（API 34 NPE 现场）。
     */
    @Test
    public void repairsDecoySourceDirFromPristineSnapshot() throws Exception {
        File real = File.createTempFile("target-", ".apk");
        real.deleteOnExit();
        ApplicationInfo snapshot = alloc(ApplicationInfo.class);
        snapshot.packageName = "com.decoy.one";
        snapshot.sourceDir = real.getAbsolutePath();
        snapshot.publicSourceDir = real.getAbsolutePath();
        ApkLoader.rememberPristine(snapshot);

        ApplicationInfo ai = alloc(ApplicationInfo.class);
        ai.packageName = "com.decoy.one";
        String decoy = "/data/user/0/com.decoy.one/x/x/x/x";
        ai.sourceDir = decoy;
        ai.publicSourceDir = decoy;

        ApkLoader.repairApkPaths(ai);

        assertEquals(real.getAbsolutePath(), ai.sourceDir);
        assertEquals(real.getAbsolutePath(), ai.publicSourceDir);
    }

    /** 壳写的是另一个可读路径时不动它，避免覆盖合法改写。 */
    @Test
    public void keepsReadableSourceDir() throws Exception {
        File real = File.createTempFile("target-", ".apk");
        real.deleteOnExit();
        File other = File.createTempFile("other-", ".apk");
        other.deleteOnExit();

        ApplicationInfo snapshot = alloc(ApplicationInfo.class);
        snapshot.packageName = "com.decoy.two";
        snapshot.sourceDir = real.getAbsolutePath();
        ApkLoader.rememberPristine(snapshot);

        ApplicationInfo ai = alloc(ApplicationInfo.class);
        ai.packageName = "com.decoy.two";
        ai.sourceDir = other.getAbsolutePath();

        ApkLoader.repairApkPaths(ai);

        assertEquals(other.getAbsolutePath(), ai.sourceDir);
    }


    /** 已安装目标：真实 sourceDir + 真实 lib 目录 → 保留真实路径。 */
    @Test
    public void usesInstalledPathsWhenReadable() throws Exception {
        File apk = File.createTempFile("installed-", ".apk");
        apk.deleteOnExit();
        File lib = new File(System.getProperty("java.io.tmpdir"), "mm-lib-" + apk.getName());
        lib.mkdirs();
        lib.deleteOnExit();

        ApplicationInfo ai = alloc(ApplicationInfo.class);
        ai.sourceDir = apk.getAbsolutePath();
        ai.nativeLibraryDir = lib.getAbsolutePath();

        assertTrue(NativeLibs.useInstalledPaths(ai));
    }

    /** lib 目录不存在（未安装 / 预装解包缺失）→ 回退沙箱。 */
    @Test
    public void fallsBackWhenLibDirMissing() throws Exception {
        File apk = File.createTempFile("installed-", ".apk");
        apk.deleteOnExit();

        ApplicationInfo ai = alloc(ApplicationInfo.class);
        ai.sourceDir = apk.getAbsolutePath();
        ai.nativeLibraryDir = "/nonexistent/lib/arm64-v8a";

        assertTrue(!NativeLibs.useInstalledPaths(ai));
    }

    /** sourceDir 不可读（伪路径）→ 回退沙箱。 */
    @Test
    public void fallsBackWhenSourceDirUnreadable() {
        ApplicationInfo ai = alloc(ApplicationInfo.class);
        ai.sourceDir = "/data/user/0/com.x/decoy/decoy";
        ai.nativeLibraryDir = null;

        assertTrue(!NativeLibs.useInstalledPaths(ai));
    }

    /** 纯 Java 目标（无 nativeLibraryDir）也用真实路径，无需沙箱。 */
    @Test
    public void usesInstalledPathsWhenNoNativeLibs() throws Exception {
        File apk = File.createTempFile("installed-", ".apk");
        apk.deleteOnExit();

        ApplicationInfo ai = alloc(ApplicationInfo.class);
        ai.sourceDir = apk.getAbsolutePath();
        ai.nativeLibraryDir = null;

        assertTrue(NativeLibs.useInstalledPaths(ai));
    }

    @Test
    public void toleratesMissingApplicationInfo() {        ApkLoader.Loaded loaded = loadedWith(alloc(ApplicationInfo.class));
        ActivityInfo info = alloc(ActivityInfo.class);
        info.applicationInfo = null;
        loaded.patchInfo(info);
        assertNull(info.applicationInfo);
        loaded.patchInfo(null);
    }

    /**
     * 宿主清单只声明 {@code :target}，任何其它 {@code <宿主包>:<后缀>} 进程都只能
     * 来自目标组件自己声明的 android:process（如 360 加固的 :c10086.activity），
     * 必须按目标进程处理；宿主主进程和相近包名不能被误判。
     */
    @Test
    public void treatsSecondaryTargetProcessAsClone() {
        String host = "com.minimundo.next";
        assertTrue(TargetProcess.decide(host + ":target", host + ":target", host));
        assertTrue(TargetProcess.decide(host + ":c10086.activity",
                host + ":c10086.activity", host));
        assertTrue(TargetProcess.decide("com.aurora.inject", host + ":p0", host));
        assertFalse(TargetProcess.decide(host, host, host));
        assertFalse(TargetProcess.decide(host + "2", host + "2", host));
        assertFalse(TargetProcess.decide("", "", host));
    }

}
