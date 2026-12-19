package com.minimundo.next.clone;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.util.Log;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 目标 JobService 生命周期驱动（对齐 Mundo 服务壳对 JobScheduler 的承载）。
 *
 * <p>占坑壳 {@link CloneStubJobService} 的 {@code onStartJob/onStopJob} 转发到这里：
 * 按 {@code JobParameters.getJobId} 反查真实目标 JobService（提交时由
 * {@code core.JobSchedulerHandler} 记录），实例化后注入宿主侧 base context 与目标
 * Application（复用 {@link ServiceDispatcher#attachService}），再调 {@code onCreate}
 * 与 {@code onStartJob/onStopJob}。同一目标类在进程内复用同一实例。</p>
 *
 * <p>返回值原样透传目标的语义：{@code onStartJob} 返回 true 表示任务仍在进行，
 * 之后目标自己调 {@code jobFinished(params, ...)} 结束（params 里带的是系统回调，
 * 能直接通知 JobScheduler）；返回 false 表示已结束。</p>
 */
public final class JobDispatcher {

    private static final String TAG = "MiniMundo";

    /** 目标 JobService 类名 -> 已建实例。 */
    private static final Map<String, JobService> INSTANCES = new ConcurrentHashMap<>();

    /** 实际创建实例的壳类名；销毁时不能查询可能已被 LRU 改写的 allocator。 */
    private static final Map<String, String> INSTANCE_STUBS = new ConcurrentHashMap<>();

    private JobDispatcher() {
    }

    public static boolean onStart(JobService stub, JobParameters params) {
        JobService svc = obtain(stub, params);
        if (svc == null) {
            return false;
        }
        try {
            return svc.onStartJob(params);
        } catch (Throwable t) {
            Log.w(TAG, "target onStartJob failed: " + t);
            return false;
        }
    }

    public static boolean onStop(JobService stub, JobParameters params) {
        JobService svc = obtain(stub, params);
        if (svc == null) {
            return false;
        }
        try {
            return svc.onStopJob(params);
        } catch (Throwable t) {
            Log.w(TAG, "target onStopJob failed: " + t);
            return false;
        }
    }

    /**
     * 占坑壳被系统销毁（job 取消/unbind）时转发目标实例生命周期：按
     * {@code JobAllocator.stubFor} 反查该壳承载的目标 JobService，逐个
     * {@code onDestroy} 并从实例表移除，避免实例与回调长期滞留。
     */
    public static void onStubDestroyed(JobService stub) {
        String stubClass = stub.getClass().getName();
        for (Map.Entry<String, JobService> e : INSTANCES.entrySet()) {
            if (!stubClass.equals(INSTANCE_STUBS.get(e.getKey()))) {
                continue;
            }
            if (INSTANCES.remove(e.getKey(), e.getValue())) {
                INSTANCE_STUBS.remove(e.getKey(), stubClass);
                try {
                    e.getValue().onDestroy();
                } catch (Throwable t) {
                    Log.w(TAG, "target job onDestroy failed: " + e.getKey(), t);
                }
                Log.i(TAG, "target job service destroyed: " + e.getKey());
            }
        }
    }

    /** 目标切换等场景下销毁全部目标 JobService 实例（由 CloneRuntime.reset 调用）。 */
    public static void releaseAll() {
        for (Map.Entry<String, JobService> e : INSTANCES.entrySet()) {
            try {
                e.getValue().onDestroy();
            } catch (Throwable t) {
                Log.w(TAG, "target job onDestroy failed: " + e.getKey(), t);
            }
        }
        if (!INSTANCES.isEmpty()) {
            Log.i(TAG, "target job services released: " + INSTANCES.size());
        }
        INSTANCES.clear();
        INSTANCE_STUBS.clear();
    }

    /** 按 JobId 反查（或建）目标 JobService 实例；失败返回 null。 */
    private static synchronized JobService obtain(JobService stub, JobParameters params) {
        int jobId = params.getJobId();
        String target = JobAllocator.targetForJob(jobId);
        if (target == null) {
            Log.w(TAG, "job dispatch skipped: unknown jobId=" + jobId);
            return null;
        }
        JobService existing = INSTANCES.get(target);
        if (existing != null) {
            ServiceDispatcher.rebindToken(existing, stub);
            return existing;
        }
        ApkLoader.Loaded loaded = CloneRuntime.loaded();
        if (loaded == null) {
            // 持久化 Job 可以在没有 Activity 启动的情况下冷拉起 :target。
            loaded = CloneRuntime.ensureLoaded();
        }
        if (loaded == null) {
            Log.w(TAG, "job dispatch skipped: clone runtime not ready");
            return null;
        }
        try {
            Class<?> c = loaded.classLoader.loadClass(target);
            JobService svc = (JobService) c.newInstance();
            ServiceDispatcher.attachService(svc, loaded, target, stub);
            svc.onCreate();
            INSTANCES.put(target, svc);
            INSTANCE_STUBS.put(target, stub.getClass().getName());
            Log.i(TAG, "target job service created: " + target + " (jobId=" + jobId + ")");
            return svc;
        } catch (Throwable t) {
            Log.w(TAG, "target job service create failed: " + target, t);
            return null;
        }
    }
}
