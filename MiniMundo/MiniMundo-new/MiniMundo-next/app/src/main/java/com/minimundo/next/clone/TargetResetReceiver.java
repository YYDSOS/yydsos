package com.minimundo.next.clone;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.util.Map;

/**
 * 切换目标时定向清理 {@code :target} 进程。
 *
 * <p>目标进程里的静态状态（已装载的 Application、ClassLoader、失败标记）
 * 不能跨目标复用；宿主在主进程改完配置后发一个显式广播，让目标进程自行
 * 退出，下一次占坑启动就会用新目标重新 bootstrap。</p>
 */
public class TargetResetReceiver extends BroadcastReceiver {

    public static final String ACTION_RESET = "com.minimundo.next.action.RESET_TARGET";

    /** 广播保护：只有本签名应用能触发目标进程自杀。 */
    public static final String PERMISSION_RESET =
            "com.minimundo.next.permission.RESET_TARGET";

    private static final String TAG = "MiniMundoNext";

    private static TargetResetReceiver sRegistered;

    /**
     * 在 {@code :target} 进程内动态注册。
     *
     * <p>原先写成清单里的 {@code <receiver android:process=":target">}：宿主发
     * 广播时如果目标进程刚好已经退出，AMS 会<b>为了送这个广播重新拉起</b>
     * {@code :target}，新进程 300ms 后自杀——而宿主此时正好把新目标的启动
     * intent 投进这个进程，于是新目标被连带杀死，表现为"从 A 切 B 有时切
     * 不过去"。动态注册只存在于活着的进程里，广播送不到时就是纯 no-op，
     * 不会凭空造进程。</p>
     */
    public static synchronized void registerIfTargetProcess(Context ctx) {
        if (ctx == null || sRegistered != null) {
            return;
        }
        TargetResetReceiver r = new TargetResetReceiver();
        IntentFilter filter = new IntentFilter(ACTION_RESET);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(r, filter, PERMISSION_RESET, null,
                        Context.RECEIVER_NOT_EXPORTED);
            } else {
                ctx.registerReceiver(r, filter, PERMISSION_RESET, null);
            }
            sRegistered = r;
            Log.i(TAG, "reset receiver registered in target process");
        } catch (Throwable t) {
            Log.w(TAG, "reset receiver register failed", t);
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        Log.i(TAG, "target reset requested, killing :target process");
        finishRemnantActivities();
        try {
            CloneRuntime.reset();
        } catch (Throwable t) {
            Log.w(TAG, "clone runtime reset failed", t);
        }
        // 给 AMS 一点时间处理 finish/removeTask 的 binder（否则进程先死、
        // 任务栈没删掉，旧 Activity 还是会被重投）。300ms 后无条件退出。
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                Process.killProcess(Process.myPid());
            }
        }, 300);
    }

    /**
     * 先把本进程残留的 Activity 移出任务栈，再自杀。
     *
     * <p>进程死亡时 AMS 会把"仍在前台可见"的 Activity 重投给下一个进程。
     * 那一刻 {@code :target} 已换成新目标，旧 intent 只能落到失败页，还会
     * 带着目标 app 的 savedInstanceState（Fragment 类名、主题资源）把壳
     * 页面还原崩（现场见 mcloud 的 {@code Fragment$InstantiationException}）。
     * 任务栈移干净后 AMS 不再重投，切换目标的操作语义才闭合。</p>
     */
    private static void finishRemnantActivities() {
        try {
            Object thread = ActivityThreadCompat.current();
            Object records = Reflect.get(thread, "mActivities");
            if (!(records instanceof Map)) {
                return;
            }
            int finished = 0;
            for (Object record : ((Map<?, ?>) records).values()) {
                if (record == null) {
                    continue;
                }
                Object activity = Reflect.get(record, "activity");
                if (!(activity instanceof Activity)) {
                    continue;
                }
                Activity a = (Activity) activity;
                if (!a.isFinishing()) {
                    a.finishAndRemoveTask();
                    finished++;
                }
            }
            Log.i(TAG, "remnant activities removed from task: " + finished);
        } catch (Throwable t) {
            Log.w(TAG, "finish remnant activities failed", t);
        }
    }
}
