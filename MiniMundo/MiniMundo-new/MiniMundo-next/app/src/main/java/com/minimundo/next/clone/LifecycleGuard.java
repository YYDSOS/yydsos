package com.minimundo.next.clone;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 生命周期 {@code mCalled} 补位的判定逻辑。
 *
 * <p>框架在 {@code Activity.performCreate/performStart/...} 里先置
 * {@code mCalled=false}，回调结束再检查；壳 Activity 若整段接管生命周期而
 * 不调 {@code super}，检查就抛 {@link android.util.SuperNotCalledException}
 * 并直接杀掉克隆进程（greenpoint 现场每 5ms 一次）。</p>
 *
 * <p>补位只对"目标 Activity + 该阶段未调 super + 已知生命周期阶段"生效；
 * 宿主 Activity 保持框架原语义。</p>
 */
public final class LifecycleGuard {

    private static final Set<String> STAGES = new HashSet<String>(Arrays.asList(
            "onCreate",
            "onStart",
            "onRestart",
            "onResume",
            "onPause",
            "onStop",
            "onDestroy",
            "onPostCreate",
            "onNewIntent",
            "onRestoreInstanceState"));

    private LifecycleGuard() {
    }

    /** 该阶段是否存在 {@code mCalled} 检查（未知阶段一律不动）。 */
    public static boolean isLifecycleStage(String stage) {
        return stage != null && STAGES.contains(stage);
    }

    /**
     * 是否需要把 {@code mCalled} 补成 true。
     *
     * @param targetActivity 是否目标（壳）Activity
     * @param called         回调返回后 {@code Activity.mCalled} 的当前值
     * @param stage          生命周期阶段名
     */
    public static boolean shouldForce(boolean targetActivity, boolean called, String stage) {
        return targetActivity && !called && isLifecycleStage(stage);
    }

    /**
     * 是否框架的 {@code SuperNotCalledException}。
     *
     * <p>该类是 @hide API，公共 android.jar 里缺失（R8 会报 Missing class），
     * 只能按类名判等；真机上它确实存在。</p>
     */
    public static boolean isSuperNotCalled(Throwable t) {
        return t != null
                && "android.util.SuperNotCalledException".equals(t.getClass().getName());
    }

    /** 统一的 bypass 日志行（便于真机日志里 rg 定位）。 */
    public static String skipMessage(String className, String stage, String why) {
        return "lifecycle bypass: " + className + "." + stage + " " + why;
    }
}
