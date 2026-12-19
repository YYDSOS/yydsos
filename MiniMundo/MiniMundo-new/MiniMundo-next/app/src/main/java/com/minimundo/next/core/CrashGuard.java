package com.minimundo.next.core;

import android.util.Log;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;

/**
 * 目标进程崩溃拦截与取证（对齐 Mundo 的 crash 兜底）。
 *
 * <p>克隆环境里目标 app 的崩溃点绝大多数是<b>环境差异</b>而不是目标自身 bug：
 * 取不到真实 uid、provider 没装在它期待的进程、AMS 拒绝未导出组件……这些在真机
 * 上不会发生，在克隆里必然发生。放任未捕获异常走默认 handler 会直接杀进程，
 * 用户只看到"点一下就闪退"，且下一次启动丢失全部现场。</p>
 *
 * <p>所以这里接管
 * {@code Thread.setDefaultUncaughtExceptionHandler}：</p>
 * <ul>
 *   <li>把异常完整栈（含 cause 链与 RemoteException 里的 server 栈）追加写入
 *       {@code filesDir/mm_crash.log}，诊断页可复制，进程死了也不丢；</li>
 *   <li>按 {@link #isFatalForProcess} 判定是否真致命：<b>主线程</b>的未捕获异常
 *       一律致命（{@code Looper.loop()} 不捕获 dispatchMessage 抛出的异常，异常
 *       逃出即主线程终止，进程留下也不再处理任何消息），交回原 handler 结束进程；
 *       <b>后台线程</b>的异常记录后吞掉，只死那条线程、进程继续服务；</li>
 *   <li>崩溃计数供宿主界面判断"反复崩溃"并给出可读提示。</li>
 * </ul>
 *
 * <p>绝不吞主线程的 {@code OutOfMemoryError}/ {@code StackOverflowError}：
 * 进程状态已不可信，继续跑只会制造更难查的二次崩溃。</p>
 */
public final class CrashGuard {

    private static final String TAG = "MiniMundo";
    private static final String FILE = "mm_crash";

    private static volatile Thread.UncaughtExceptionHandler sPrevious;
    private static volatile boolean sInstalled;
    private static volatile int sHandled;

    private CrashGuard() {
    }

    /** 安装崩溃拦截（幂等）。应在目标进程 hook 装好之后调用。 */
    public static void install() {
        if (sInstalled) {
            return;
        }
        synchronized (CrashGuard.class) {
            if (sInstalled) {
                return;
            }
            sPrevious = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override
                public void uncaughtException(Thread thread, Throwable ex) {
                    handle(thread, ex);
                }
            });
            sInstalled = true;
            Log.i(TAG, "crash guard installed (previous="
                    + (sPrevious != null ? sPrevious.getClass().getName() : "none") + ")");
        }
    }

    /** 已拦截的崩溃次数（宿主界面用来识别崩溃循环）。 */
    public static int handledCount() {
        return sHandled;
    }

    /**
     * 重新接管崩溃处理器。
     *
     * <p>目标 app 自己的崩溃 SDK（com.excelliance 现场是 {@code CrashHandler}、
     * 常见还有 Bugly/Firebase）会在 {@code Application.onCreate} 里调
     * {@code Thread.setDefaultUncaughtExceptionHandler} 装它们自己的处理器，
     * 把我们的兜底顶掉——此后崩溃仍走目标那条路，取证与降级全部失效。</p>
     *
     * <p>在目标 Application 初始化完成后调用即可把最外层抢回来。不覆盖原来的
     * 记录：被顶掉期间的 {@code previous} 已是目标的处理器，这里重新记录一次，
     * 致命时仍会交还给目标（它的崩溃上报因此不会被我们掐断）。</p>
     */
    public static void retake() {
        Thread.UncaughtExceptionHandler current =
                Thread.getDefaultUncaughtExceptionHandler();
        if (current != null && current.getClass().getName().startsWith("com.minimundo.next.")) {
            return; // 还是我们的，无需重装
        }
        synchronized (CrashGuard.class) {
            current = Thread.getDefaultUncaughtExceptionHandler();
            if (current != null
                    && current.getClass().getName().startsWith("com.minimundo.next.")) {
                return;
            }
            sPrevious = current;
            sInstalled = true;
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override
                public void uncaughtException(Thread thread, Throwable ex) {
                    handle(thread, ex);
                }
            });
            Log.i(TAG, "crash guard retaken (displaced="
                    + (current != null ? current.getClass().getName() : "none") + ")");
        }
    }

    private static void handle(Thread thread, Throwable ex) {
        sHandled++;
        boolean main = thread == android.os.Looper.getMainLooper().getThread();
        boolean fatal = isFatalForProcess(main, ex);
        String report = describe(thread, ex, main, fatal);
        Log.e(TAG, "uncaught exception on " + thread.getName() + " (fatal=" + fatal + ")");
        Log.e(TAG, report);
        append(report);
        // 直接事件流不依赖 logcat 通道：崩溃根因类名 + 顶层帧保证事件日志里有可判读的现场。
        LogCapture.event("crash thread=" + thread.getName() + " fatal=" + fatal
                + " root=" + rootOf(ex));
        // 取证无条件完成。是否干预交给"崩溃兜底"开关：关闭时任何异常都交回原
        // handler（系统默认会杀进程，等于完全恢复系统语义），只额外留下取证；
        // 开启时维持既有语义——致命交回、后台非致命吞掉。
        boolean swallow = !fatal && CompatFlags.crashGuard();
        if (!swallow) {
            Thread.UncaughtExceptionHandler previous = sPrevious;
            if (previous != null) {
                previous.uncaughtException(thread, ex);
            }
        }
        // 吞掉（非致命 + 开关开启）：只有后台线程会走到这里——它一死不影响进程
        // 其余部分（Binder 线程池、主线程的消息循环都还在）。
    }

    /**
     * 是否必须结束进程。
     *
     * <p>判据：内存/栈彻底耗尽（进程不可信），或异常发生在主线程（主线程无法
     * 从 {@code Looper.loop()} 的异常中恢复）。后台线程的异常只终止该线程，
     * 进程其余部分完好，记录后吞掉即可。</p>
     */
    static boolean isFatalForProcess(boolean main, Throwable ex) {
        Throwable t = rootOf(ex);
        if (t instanceof OutOfMemoryError || t instanceof StackOverflowError) {
            return true;
        }
        // 主线程任何未捕获异常都致命：Looper.loop() 没有兜住 dispatchMessage
        // 抛出的异常，异常逃出 loop 后主线程直接终止。此时即使不 kill 进程，
        // 留下的也只是一个不再处理任何消息的空壳（界面冻结、ANR），比干净退出
        // 更难诊断。所以主线程一律交回原 handler。
        return main;
    }

    /** 取最内层 cause（RemoteException 的 server 栈就在 cause 里）。 */
    public static Throwable rootOf(Throwable ex) {
        Throwable t = ex;
        int guard = 0;
        while (t != null && t.getCause() != null && t.getCause() != t && guard++ < 20) {
            t = t.getCause();
        }
        return t != null ? t : ex;
    }

    private static String describe(Thread thread, Throwable ex, boolean main, boolean fatal) {
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        pw.println("=== " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS",
                java.util.Locale.US).format(new java.util.Date())
                + " thread=" + thread.getName() + " main=" + main + " fatal=" + fatal);
        pw.println("process=" + android.os.Process.myPid()
                + " pkg=" + safePackage());
        pw.println("target=" + safeTarget());
        ex.printStackTrace(pw);
        // 目标 app 常对系统查询结果直接 first()：崩在混淆帧里时异常本身
        // 看不出是哪次查询给了空表，这里带上主线程最近的空结果记录。
        pw.println("--- empty binder results (main thread, recent)");
        pw.print(BinderTrace.dump());
        // RemoteException 的 "Remote stack trace" 已在 cause 的 message 里，
        // 但服务端栈常被截断，这里补一次完整 cause 链，避免漏看真实拒绝点。
        Throwable cause = ex.getCause();
        int depth = 0;
        while (cause != null && cause != ex && depth++ < 10) {
            pw.println("--- cause[" + depth + "] " + cause.getClass().getName()
                    + ": " + cause.getMessage());
            cause = cause.getCause();
        }
        pw.flush();
        return sw.toString();
    }

    private static String safePackage() {
        try {
            android.content.Context ctx = Engine.context();
            return ctx != null ? ctx.getPackageName() : "?";
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String safeTarget() {
        try {
            return com.minimundo.next.clone.CloneConfig.target();
        } catch (Throwable t) {
            return "?";
        }
    }

    /**
     * 崩溃报告文件名：主进程 {@code mm_crash.log}，目标进程 {@code mm_crash_target.log}。
     *
     * <p>不能用 {@code ctx.getApplicationInfo().processName} 推后缀：进程身份改写后
     * 它可能等于目标包名（与 {@code getPackageName()} 相同），{@code suffixFor} 会
     * 把 {@code :target} 的崩溃误判成主进程。必须与 {@code LogCapture.start} 一样
     * 用 {@code TargetProcess.isTarget()} 判定。</p>
     */
    static String crashFileName(boolean targetProcess) {
        return FILE + (targetProcess ? "_target" : "") + ".log";
    }

    /** 追加写入崩溃报告；与 logcat 共用连续编号轮转，不丢弃历史现场。 */
    private static void append(String text) {
        try {
            android.content.Context ctx = Engine.context();
            if (ctx == null) {
                return;
            }
            append(LogCapture.processLogFile(ctx), text);
        } catch (Throwable ignored) {
            // 取证失败不能反噬：这里已经在处理崩溃路径上了。
        }
    }

    static void append(File file, String text) throws java.io.IOException {
        LogCapture.append(file, text);
    }
}
