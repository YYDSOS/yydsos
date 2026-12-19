package com.minimundo.next;

import android.app.Application;
import android.content.Context;

import com.minimundo.next.core.Engine;
import com.minimundo.next.core.HiddenApiBypass;

/**
 * 宿主 Application。attachBaseContext（可及的最早 Java 入口）完成
 * hidden API 豁免与引擎 attach；provider 安装（BootstrapProvider，早于本
 * onCreate）已由框架触发引擎自举，本类只兜底确保时序。
 */
public class EngineApp extends Application {

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        // 必须先于 hidden API、Provider 与免安装包 prepare 启动：目标可能在 Provider
        // 阶段就失败，等到 onCreate 再启动 logcat 会丢掉整个 :target 进程的现场。
        startLogCapture(base);
        // LSP AndroidHiddenApiBypass 移植版全量豁免：经 MethodHandle.artFieldOrMethod
        // 偏移 + NeverCall 测得的 ArtMethod/ArtField 步长改写桩方法 artMethod，
        // 调 VMRuntime.setHiddenApiExemptions(["L"])。sCache / Singleton /
        // ActivityThread 字段全在 hidden 名下，必须先豁免。
        // 静态块已吞异常置 initFailed，这里再兜一层 Throwable：两套全挂时
        // 进程仍要起来（宿主自身功能可用，诊断页可见失败线索）。
        boolean exempted = false;
        try {
            exempted = HiddenApiBypass.setFullExemptions();
        } catch (Throwable t) {
            android.util.Log.w("MiniMundo",
                    "HiddenApiBypass init failed, fallback to HiddenApiGate", t);
        }
        if (!exempted) {
            try {
                // 旧 Mundo 式指针漫步兜底（LSP 初始化失败时仍尝试），保持既有行为。
                com.minimundo.next.core.HiddenApiGate.bypass();
            } catch (Throwable t) {
                android.util.Log.e("MiniMundo", "HiddenApiGate also failed", t);
            }
        }
        Engine.attach(base);
    }

    /** 各早期入口共用；LogCapture 自身保证每个进程只启动一次。 */
    public static void startLogCapture(Context context) {
        if (com.minimundo.next.core.CompatFlags.logCapture(context)) {
            com.minimundo.next.core.LogCapture.start(context);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        startLogCapture(this);
        Engine.selfBootstrap();
        // :target 进程：抢在代理 Activity 之前把目标 prepare 段丢到后台，
        // 首次打开目标时主线程少等这一段（详见 CloneRuntime.preloadOnProcessStart）。
        // 切换目标的清理通道必须在本进程活着时才有接收者（清单 receiver 会在
        // 进程已死时被广播强行拉起，随后自杀带走新目标的启动）。
        com.minimundo.next.clone.TargetProcess.registerResetReceiver(this);
        com.minimundo.next.clone.CloneRuntime.preloadOnProcessStart();
    }
}
