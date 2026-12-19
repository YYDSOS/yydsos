package com.minimundo.next.core;

import android.content.pm.ApplicationInfo;
import android.security.NetworkSecurityPolicy;
import android.util.Log;

import com.minimundo.next.clone.ApkLoader;
import com.minimundo.next.clone.Reflect;

/**
 * cleartext HTTP 策略对齐（"一部分软件没有网络"的修复）。
 *
 * <p>时序：宿主 handleBindApplication 用宿主 info 装策略单例（宿主
 * targetSdk 28 → 默认拒绝）；目标 makeApplication 时
 * NetworkSecurityConfigProvider.handleNewApplication 用目标 info 重装
 * libcore 单例——networkSecurityConfigRes 已被清零，目标走
 * DefaultConfigSource，"允许" = targetSdkVersion &lt; 28。于是 targetSdk
 * ≥ 28 且不带 NSC 的目标（或 NSC 规则被清掉的）对 cleartext 一律拒绝，
 * http 端点直接 {@code CleartextNotPermitted}——表现即"部分应用没网"：
 * 纯 https 的目标正常，混用 http 的（含 SDK 内嵌 http 域名）全断。</p>
 *
 * <p>对齐语义：还原目标自己声明的意图——targetSdk &lt; 28（原生默认
 * 允许）、manifest {@code usesCleartextTraffic=true}、或目标原本带自己
 * 的 NSC（res id 已清零、规则无法在进程内求值，按宽松处理）。命中即把
 * libcore 单例换成全局放行版本；setCleartextTrafficPermitted 是 hidden
 * API，HiddenApiGate 全量豁免后普通反射可用，失败静默跳过（纯 https
 * 目标不受影响）。</p>
 */
public final class NetCompat {

    private static final String TAG = "MiniMundo";

    /** 目标原始 networkSecurityConfigRes（alignApplicationInfo 清零前捕获）。 */
    private static volatile int sOriginalNscRes;

    private NetCompat() {
    }

    /** 清零前捕获原始 NSC res id，作为"目标自带 NSC"信号；只记第一个非零值。 */
    public static void noteOriginalNscRes(int res) {
        if (res != 0 && sOriginalNscRes == 0) {
            sOriginalNscRes = res;
        }
    }

    /** 策略判定（纯逻辑，可单测）。 */
    static boolean shouldPermit(int targetSdk, boolean usesCleartext, boolean hasOwnNsc) {
        return targetSdk < 28 || usesCleartext || hasOwnNsc;
    }

    /** 目标装载完成后调用：按目标声明意图放行 cleartext（幂等）。 */
    public static void apply(ApkLoader.Loaded loaded) {
        try {
            ApplicationInfo ai = (ApplicationInfo) Reflect.get(loaded.loadedApk, "mApplicationInfo");
            if (ai == null || loaded.targetPackage == null
                    || !loaded.targetPackage.equals(ai.packageName)) {
                return;
            }
            boolean usesCleartext =
                    (ai.flags & ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC) != 0;
            int nsc = sOriginalNscRes;
            Object currentNsc = Reflect.get(ai, "networkSecurityConfigRes");
            if (currentNsc instanceof Integer && (Integer) currentNsc != 0) {
                nsc = (Integer) currentNsc;
            }
            boolean want = shouldPermit(ai.targetSdkVersion, usesCleartext, nsc != 0);
            NetworkSecurityPolicy policy = NetworkSecurityPolicy.getInstance();
            boolean now = policy.isCleartextTrafficPermitted();
            Log.i(TAG, "cleartext policy: target=" + loaded.targetPackage
                    + " sdk=" + ai.targetSdkVersion + " usesCleartext=" + usesCleartext
                    + " nsc=" + nsc + " want=" + want + " current=" + now);
            if (want && !now) {
                policy.getClass()
                        .getMethod("setCleartextTrafficPermitted", boolean.class)
                        .invoke(policy, true);
                Log.i(TAG, "cleartext policy -> permitted");
            }
        } catch (Throwable t) {
            Log.w(TAG, "cleartext policy apply failed", t);
        }
    }
}
