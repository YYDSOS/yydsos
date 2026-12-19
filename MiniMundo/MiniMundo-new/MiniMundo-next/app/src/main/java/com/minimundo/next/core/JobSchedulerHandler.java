package com.minimundo.next.core;

import android.app.job.JobInfo;
import android.content.ComponentName;
import android.util.Log;

import com.minimundo.next.clone.CloneConfig;
import com.minimundo.next.clone.JobAllocator;

import java.lang.reflect.Method;

/**
 * JobScheduler 拦截（对齐 Mundo 对 JobScheduler 的占坑处理）。
 *
 * <p>目标 app 调 {@code JobScheduler.schedule/enqueue(JobInfo)} 时，JobInfo 里的
 * 服务指向的是目标自己的 JobService——不在宿主清单里，系统会以"服务不存在/无权"
 * 拒绝。这里把 JobInfo 复制一份、服务换成宿主清单里的 {@link
 * com.minimundo.next.clone.CloneStubJobService} 坑位，并把 JobId 与真实目标类记下，
 * 由 {@link com.minimundo.next.clone.JobDispatcher} 在回调时还原。</p>
 *
 * <p>SDK 只暴露了 {@code JobInfo.Builder(int, ComponentName)}（无拷贝构造），
 * 因此直接反射改写 JobInfo 的 {@code mService} 字段（final，ART 允许 setAccessible
 * 后写入）。任何一步失败都保持原 JobInfo 透传——最坏情况与未 hook 时一致
 * （任务提交可能失败），不会让原本可用的任务回归。</p>
 */
public final class JobSchedulerHandler extends ServiceCacheHook.BlockadeHandler {

    private static final String TAG = "MiniMundo";

    /** 已打过"改写失败"日志的 JobService 类（WorkManager 会反复重试）。 */
    private static final java.util.Set<String> SKIPPED_LOGGED =
            java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    JobSchedulerHandler(String service, Object origin) {
        super(service, origin);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String name = method.getName();
        if (args != null && ("schedule".equals(name) || "enqueue".equals(name))) {
            rewriteJobInfo(args);
        }
        return super.invoke(proxy, method, args);
    }

    /** 扫描参数找指向目标包的 JobInfo，就地换成宿主坑位版本；无匹配保持不动。 */
    private static void rewriteJobInfo(Object[] args) {
        if (!CloneConfig.enabled()) {
            return;
        }
        android.content.Context host = Engine.context();
        if (host == null) {
            return;
        }
        String target = CloneConfig.target();
        for (int i = 0; i < args.length; i++) {
            if (!(args[i] instanceof JobInfo)) {
                continue;
            }
            JobInfo job = (JobInfo) args[i];
            ComponentName svc = job.getService();
            if (svc == null || !target.equals(svc.getPackageName())) {
                continue;
            }
            String stubClass = JobAllocator.allocate(svc.getClassName());
            ComponentName stub = new ComponentName(host.getPackageName(), stubClass);
            if (com.minimundo.next.clone.Reflect.set(job, "mService", stub)) {
                JobAllocator.recordJob(job.getId(), svc.getClassName());
                Log.i(TAG, "jobscheduler redirect: jobId=" + job.getId() + " "
                        + svc.getClassName() + " -> " + stubClass);
            } else if (SKIPPED_LOGGED.add(svc.getClassName())) {
                // WorkManager 按退避策略反复 schedule，同一条失败日志会刷屏
                // （logs11 里 26 行）；每个类只记一次。
                Log.w(TAG, "jobscheduler rewrite skipped: mService not writable ("
                        + svc.getClassName() + ")");
            }
            return;
        }
    }
}
