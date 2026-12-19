package com.minimundo.next.clone;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

/**
 * JobService 占坑分配器（对齐 Mundo 服务壳 {@code w90 extends JobService}）。
 *
 * <p>JobScheduler 提交任务时，系统按 {@code JobInfo.getService} 去清单里找服务再
 * bind 并回调 {@code onStartJob}——目标 app 的 JobService 不在宿主清单里，直接提交
 * 会因"服务不存在"失败。于是准备一批清单预声明的 {@link CloneStubJobService}，把
 * {@code JobInfo} 的服务改成某个坑位（见 {@code core.JobSchedulerHandler}），系统
 * 就在坑位壳里回调，壳再转给真实目标 JobService（见 {@link JobDispatcher}）。</p>
 *
 * <p>JobId 在单个 app 内唯一（系统强约束），因此 {@code jobId -> 目标 JobService 类}
 * 是一张稳定映射：onStartJob/onStopJob 拿到的 {@code JobParameters.getJobId}
 * 即可反查真实目标。</p>
 *
 * <p>两张映射都会持久化到 {@code job_alloc.properties}：宿主进程被系统回收后
 * 已排队的 Job 仍会拉起坑位服务，而进程内表已清空——不还原就会出现
 * {@code targetForJob} 返回 null、任务被静默丢弃。文件写入走"临时文件 +
 * rename"原子替换，避免读方拿到半截 Properties。</p>
 */
public final class JobAllocator {

    private static final String TAG = "MmJobAlloc";
    private static final String FILE = "job_alloc.properties";

    /** 池内的 stub 类全名（清单里必须逐个声明）。 */
    private static final String[] POOL = {
            "com.minimundo.next.clone.CloneStubJobService",
            "com.minimundo.next.clone.CloneStubJobService$Stub1",
            "com.minimundo.next.clone.CloneStubJobService$Stub2",
            "com.minimundo.next.clone.CloneStubJobService$Stub3",
            "com.minimundo.next.clone.CloneStubJobService$Stub4",
            "com.minimundo.next.clone.CloneStubJobService$Stub5",
            "com.minimundo.next.clone.CloneStubJobService$Stub6",
            "com.minimundo.next.clone.CloneStubJobService$Stub7",
    };

    /** 目标 JobService 类名 -> 占用的 stub 类名。访问序 LinkedHashMap 便于 LRU 淘汰。 */
    private static final LinkedHashMap<String, String> TARGET_TO_STUB =
            new LinkedHashMap<>(16, 0.75f, true);

    /** JobId -> 真实目标 JobService 类名。 */
    private static final ConcurrentHashMap<Integer, String> JOB_TO_TARGET =
            new ConcurrentHashMap<>();

    /** 属性文件格式：v2 显式保存目标包，不再按组件类名前缀猜归属。 */
    private static final String FORMAT_VERSION = "2";

    /** 属性文件里记录的目标包；null 表示尚未装载或读取失败。 */
    private static String sHydratedTarget;

    /** 是否已成功从磁盘还原映射（读取失败允许后续重试）。 */
    private static volatile boolean sHydrated;

    private JobAllocator() {
    }

    public static synchronized String allocate(String targetJobServiceClass) {
        hydrate();
        String existing = TARGET_TO_STUB.get(targetJobServiceClass);
        if (existing != null) {
            return existing;
        }
        String chosen = freeStub();
        TARGET_TO_STUB.put(targetJobServiceClass, chosen);
        persist();
        return chosen;
    }

    private static String freeStub() {
        for (String stub : POOL) {
            if (!TARGET_TO_STUB.containsValue(stub)) {
                return stub;
            }
        }
        // 池满：按 LRU 淘汰最久未用的目标。被淘汰目标此后再提交 Job 会
        // 重新占坑，旧 jobId -> stub 的绑定已 persist，仍能回调到壳，
        // 壳按 jobId 反查拿到旧目标类继续分发，行为一致。
        String victim = TARGET_TO_STUB.keySet().iterator().next();
        Log.w(TAG, "job stub pool exhausted, LRU kick: " + victim);
        return TARGET_TO_STUB.remove(victim);
    }

    /** 目标 JobService 类名当前占用的 stub 类名；未占用返回 null。 */
    public static synchronized String stubFor(String targetJobServiceClass) {
        hydrate();
        return TARGET_TO_STUB.get(targetJobServiceClass);
    }

    /** 是否是一个 stub 类名。 */
    public static boolean isStubClass(String className) {
        for (String stub : POOL) {
            if (stub.equals(className)) {
                return true;
            }
        }
        return false;
    }

    /** 记录 JobId 与真实目标 JobService 的对应关系（提交时写入）。 */
    public static synchronized void recordJob(int jobId, String targetJobServiceClass) {
        if (targetJobServiceClass == null) {
            return;
        }
        hydrate();
        JOB_TO_TARGET.put(jobId, targetJobServiceClass);
        persist();
    }

    /** 按 JobId 反查真实目标 JobService 类名（回调时使用）。 */
    public static String targetForJob(int jobId) {
        String hit = JOB_TO_TARGET.get(jobId);
        if (hit != null) {
            return hit;
        }
        synchronized (JobAllocator.class) {
            hydrate();
        }
        return JOB_TO_TARGET.get(jobId);
    }

    /**
     * 从磁盘还原两张映射。宿主与坑位进程各自持有独立的内存表，
     * 提交任务的进程写、执行回调的进程读。
     */
    private static void hydrate() {
        String target = CloneConfig.target();
        if (sHydrated && same(target, sHydratedTarget)) {
            return;
        }
        Context host = com.minimundo.next.core.Engine.context();
        if (host == null) {
            return;
        }
        Properties p = read();
        if (p == null) {
            // 临时 I/O 故障不能被当成“空表”永久缓存；下次回调继续尝试。
            return;
        }
        sHydrated = false;
        sHydratedTarget = target;
        JOB_TO_TARGET.clear();
        TARGET_TO_STUB.clear();
        String persistedTarget = p.getProperty("target");
        boolean currentFormat = FORMAT_VERSION.equals(p.getProperty("format"))
                && same(target, persistedTarget);
        for (String k : p.stringPropertyNames()) {
            String v = p.getProperty(k);
            if (v == null || v.isEmpty()) {
                continue;
            }
            // v2 按显式 target 过滤，库组件无需以目标包名开头。
            // 兼容旧格式：旧文件没有目标元数据，只能沿用保守的类名前缀过滤。
            if (!belongsToTarget(p, target, v)) {
                continue;
            }
            if (k.startsWith("job:")) {
                try {
                    JOB_TO_TARGET.put(Integer.parseInt(k.substring("job:".length())), v);
                } catch (NumberFormatException ignored) {
                }
            } else if (k.startsWith("stub:")) {
                String stubClass = k.substring("stub:".length());
                // 只认当前清单里真实存在的坑位：清单删过坑位后，旧属性文件里
                // 会残留已不存在的 stub 类名，allocate 直接把它交回去会让
                // JobScheduler 提交失败（服务不存在）。
                if (!isStubClass(stubClass)) {
                    continue;
                }
                if (!TARGET_TO_STUB.containsKey(v) && !TARGET_TO_STUB.containsValue(stubClass)) {
                    TARGET_TO_STUB.put(v, stubClass);
                }
            }
        }
        sHydrated = true;
        Log.i(TAG, "job alloc restore: " + TARGET_TO_STUB.size() + " stubs, "
                + JOB_TO_TARGET.size() + " jobs");
    }

    /** 全量写出当前内存表（主进程写、坑位进程读）。 */
    private static void persist() {
        Context host = com.minimundo.next.core.Engine.context();
        if (host == null) {
            return;
        }
        try {
            Properties p = new Properties();
            String target = CloneConfig.target();
            if (target == null || target.isEmpty()) {
                Log.w(TAG, "job alloc persist skipped: no target package");
                return;
            }
            p.setProperty("format", FORMAT_VERSION);
            p.setProperty("target", target);
            for (Map.Entry<String, String> e : TARGET_TO_STUB.entrySet()) {
                p.setProperty("stub:" + e.getValue(), e.getKey());
            }
            for (Map.Entry<Integer, String> e : JOB_TO_TARGET.entrySet()) {
                p.setProperty("job:" + e.getKey(), e.getValue());
            }
            store(p, host);
        } catch (Throwable t) {
            Log.w(TAG, "job alloc persist failed: " + t);
        }
    }

    private static void store(Properties p, Context host) throws Exception {
        File f = file(host);
        File parent = f.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        File tmp = new File(parent, FILE + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            p.store(out, "minimundo job allocation");
            out.getFD().sync();
        } finally {
            out.close();
        }
        if (!tmp.renameTo(f)) {
            f.delete();
            if (!tmp.renameTo(f)) {
                Log.w(TAG, "job alloc rename failed: " + tmp + " -> " + f);
            }
        }
    }

    private static Properties read() {
        Properties p = new Properties();
        try {
            FileInputStream in = new FileInputStream(file(
                    com.minimundo.next.core.Engine.context()));
            try {
                p.load(in);
            } finally {
                in.close();
            }
        } catch (java.io.FileNotFoundException firstRun) {
            // 尚未提交过任务：空表即正常态。
        } catch (Throwable t) {
            Log.w(TAG, "job alloc read failed: " + t);
            return null;
        }
        return p;
    }

    /** 纯归属判定：新格式按包元数据，旧格式保留兼容过滤。 */
    static boolean belongsToTarget(Properties p, String target, String componentClass) {
        if (FORMAT_VERSION.equals(p.getProperty("format"))) {
            return same(target, p.getProperty("target"));
        }
        return target != null && !target.isEmpty() && componentClass != null
                && componentClass.startsWith(target + ".");
    }

    private static boolean same(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static File file(Context host) {
        return new File(Sandbox.of(host).dataDir(), FILE);
    }
}
